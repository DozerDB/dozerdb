/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
// Packaged Browser single sign-on against the owned Keycloak fixture: the Browser served by the image under
// test signs in through Authorization Code with S256 PKCE and connects over verified TLS Bolt. Reader and
// administrator outcomes are read in Browser frames and confirmed independently by a native administrator
// over a direct driver. Tampered and replayed callbacks must not connect; discovery that redirects or sits
// elsewhere than a server's root supplies no providers; another server's sign-in waits for the user's
// confirmation. Across real token expiry, Browser renews once as the same user, ends a statement at its
// deadline without replaying it, and neither a disconnect during a renewal nor a refused renewal reconnects.
// Storage, cookies and the address bar must hold no token, code, verifier, state or nonce. Nothing secret is
// printed: no screenshots, traces, URLs, provider responses or error messages; a failure names its scenario,
// line and error class only.
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import https from 'node:https';
import { execFileSync } from 'node:child_process';
import { chromium } from 'playwright';
import neo4j from 'neo4j-driver';
import { requestLimitSeconds, waitLimitSeconds } from './wait_limit.mjs';

const cfg = JSON.parse(fs.readFileSync('/state/private.json'));
const issuer = `${cfg.idpOrigin}/realms/dozer-fixture`;
const tokenEndpoint = `${issuer}/protocol/openid-connect/token`;
const authEndpoint = `${issuer}/protocol/openid-connect/auth`;
// Every wait for something that must happen takes the run's wait limit; one request inside a wait takes half.
const TIMEOUT = waitLimitSeconds() * 1000;
const REQUEST = requestLimitSeconds() * 1000;
let scenario = 'initialization';
let tamperFailed = false;
// Playwright errors carry call logs with cookies and URLs: report only the scenario.
process.on('unhandledRejection', () => {
  console.error(`RESULT FAIL (${scenario}; unhandled rejection)`);
  process.exit(1);
});
const results = [];

async function check(name, operation) {
  scenario = name;
  await operation();
  results.push(name);
  console.log(`PASS ${name}`);
}

async function native(database, cypher, params = {}) {
  const driver = neo4j.driver(`bolt://${cfg.dbHost}:${cfg.boltPort}`, neo4j.auth.basic('neo4j', cfg.native.admin), {
    encrypted: 'ENCRYPTION_ON', trust: 'TRUST_CUSTOM_CA_SIGNED_CERTIFICATES',
    trustedCertificates: ['/state/tls/root.crt'], maxTransactionRetryTime: 0
  });
  const session = driver.session({ database });
  try { return await session.run(cypher, params); } finally { await session.close(); await driver.close(); }
}
const probeValue = async () => (await native('neo4j', 'MATCH (n:FixtureProbe) RETURN n.value AS value'))
  .records.map(r => r.get('value').toNumber());
const roleExists = async role => (await native('system', 'SHOW ROLES YIELD role WHERE role = $role RETURN role', { role })).records.length === 1;

function trustStore() {
  const home = '/tmp/browser-sso-home';
  for (const path of ['.pki/nssdb', '.local/share/pki/nssdb']) {
    fs.mkdirSync(`${home}/${path}`, { recursive: true });
    if (!fs.existsSync(`${home}/${path}/cert9.db`)) {
      execFileSync('certutil', ['-N', '-d', `sql:${home}/${path}`, '--empty-password']);
      execFileSync('certutil', ['-A', '-d', `sql:${home}/${path}`, '-n', 'dozer-fixture', '-t', 'C,,', '-i', '/state/tls/root.crt']);
    }
  }
  return home;
}

/** One Browser context with the sign-in traffic recorded in memory for the assertions below. */
async function session(browser) {
  const context = await browser.newContext();
  const page = await context.newPage();
  const seen = {
    authorizations: [], tokenRequests: [], tokens: [], callbacks: [], codeReferers: 0, refererChecks: [], sockets: [],
    otherServerSockets: 0, otherServerLogins: 0, otherServerBytes: []
  };
  page.on('websocket', socket => seen.sockets.push(new URL(socket.url()).hostname));
  // A Bolt connection to the crafted links' server is answered here, never on the network. This stand-in
  // accepts the first concrete Bolt version the client offers, so a client that meant to log in would send its
  // HELLO (and LOGON) next: every message after the handshake other than GOODBYE is counted, and every byte is
  // kept to search for the remembered password. The connect form's reachability check opens such a socket for
  // the address it shows: handshake, then GOODBYE, no credentials.
  await context.routeWebSocket(url => url.hostname === 'attacker.invalid', socket => {
    seen.otherServerSockets++;
    let handshaken = false;
    socket.onMessage(message => {
      const bytes = Buffer.from(message);
      seen.otherServerBytes.push(bytes);
      // A chunked Bolt message: two length bytes, then the structure marker and its signature (0x02 is GOODBYE).
      if (handshaken) { if (bytes[3] !== 0x02) seen.otherServerLogins++; return; }
      handshaken = true;
      let version = Buffer.from([0, 0, 0, 5]);
      for (let at = 4; at + 4 <= bytes.length; at += 4)
        if (bytes[at + 3] !== 0xff && bytes[at + 3] !== 0) { version = Buffer.from([0, 0, bytes[at + 2], bytes[at + 3]]); break; }
      socket.send(version);
    });
  });
  page.on('request', request => {
    // A response in the query must not leave the page in a Referer header (the server's http.log records it).
    if (!request.url().startsWith(cfg.dbOrigin + '/')) return;
    seen.refererChecks.push(request.headerValue('referer').catch(() => null).then(referer => {
      if (referer && referer.startsWith(cfg.dbOrigin + '/') && /[?&#](code|state)=/.test(referer)) seen.codeReferers++;
    }));
  });
  page.on('request', request => {
    if (request.url().startsWith(authEndpoint + '?')) seen.authorizations.push(new URL(request.url()).searchParams);
    if (request.url() === tokenEndpoint && request.method() === 'POST')
      seen.tokenRequests.push(new URLSearchParams(request.postData() || ''));
  });
  page.on('response', async response => {
    const location = response.headers().location;
    if (location && location.startsWith(cfg.redirect)) seen.callbacks.push(location);
    if (response.url() === tokenEndpoint && response.request().method() === 'POST' && response.ok())
      seen.tokens.push(await response.json());
  });
  return { context, page, seen };
}

async function signIn({ page }, user, tamper) {
  await page.goto(`${cfg.dbOrigin}/browser/`);
  await page.getByTestId('authenticationMethod').selectOption('SSO', { timeout: TIMEOUT });
  if (tamper) {
    // Rewrites only the authorization response the IdP sends back to Browser.
    await page.route(url => url.href.startsWith(`${issuer}/login-actions/`), async route => {
      try {
        const response = await route.fetch({ maxRedirects: 0 });
        const headers = response.headers();
        if (headers.location?.startsWith(cfg.redirect)) headers.location = tamper(headers.location);
        await route.fulfill({ response, headers });
      } catch {
        tamperFailed = true;
        await route.abort().catch(() => {});
      }
    });
  }
  await page.getByRole('button', { name: 'Fixture SSO' }).click({ timeout: TIMEOUT });
  await page.locator('#username').fill(user, { timeout: TIMEOUT });
  await page.locator('#password').fill(cfg.userPasswords[user]);
  await Promise.all([page.waitForURL(url => url.origin === cfg.dbOrigin, { timeout: TIMEOUT }), page.locator('#kc-login').click()]);
}

async function connected(page, user) {
  const view = page.getByTestId('frame').filter({ hasText: 'You are connected as user' }).first();
  await view.waitFor({ timeout: TIMEOUT });
  assert.match((await view.innerText()).replace(/\s+/g, ' '), new RegExp(`You are connected as user ${user}\\b`));
}

async function submit(page, command) {
  await page.getByTestId('activeEditor').click();
  const textarea = page.locator('[id^=monaco-] textarea').first();
  await textarea.press('Control+A');
  await textarea.press('Backspace');
  await textarea.pressSequentially(command);
  await page.getByTestId('editor-Run').click();
}

async function run(page, command) {
  await page.evaluate(() => document.querySelector('[data-testid="frame"]')?.setAttribute('data-sso-seen', '1'));
  await submit(page, command);
  await page.waitForFunction(wanted => {
    const newest = document.querySelector('[data-testid="frame"]');
    if (!newest || newest.hasAttribute('data-sso-seen')) return false;
    const shown = newest.querySelector('[data-testid="frameCommand"]');
    return !!shown && shown.innerText.replace(/\s+/g, ' ').includes(wanted);
  }, command, { timeout: TIMEOUT });
  return page.getByTestId('frame').first();
}

/** Runs a statement and waits until its frame shows a result or an error; returns the frame's text. */
async function answer(page, command, pattern) {
  const frame = await run(page, command);
  const deadline = Date.now() + TIMEOUT;
  for (;;) {
    const text = await frame.evaluate(el => ['frameCommand', 'frameContents', 'frameStatusbar']
      .flatMap(id => Array.from(el.querySelectorAll(`[data-testid="${id}"]`), e => e.innerText)).join(' ')
      .replace(/\s+/g, ' '));
    if (pattern.test(text)) return text;
    if (Date.now() > deadline) throw new assert.AssertionError({ message: 'frame did not show the expected answer' });
    await new Promise(resolve => setTimeout(resolve, 250));
  }
}

/** Every secret value the sign-in produced. */
function secrets(seen) {
  const values = [];
  for (const q of seen.authorizations) values.push(q.get('state'), q.get('nonce'), q.get('code_challenge'));
  for (const q of seen.tokenRequests) values.push(q.get('code'), q.get('code_verifier'), q.get('refresh_token'));
  for (const t of seen.tokens) values.push(t.access_token, t.refresh_token, t.id_token);
  for (const t of seen.tokens) for (const jwt of [t.access_token, t.id_token]) if (jwt) values.push(...jwt.split('.'));
  return values.filter(v => typeof v === 'string' && v.length >= 16);
}

async function noCredentialPersisted({ page, context, seen }) {
  const stored = await page.evaluate(() => JSON.stringify({
    local: Object.fromEntries(Object.entries(localStorage)),
    session: Object.fromEntries(Object.entries(sessionStorage)),
    url: location.href, cookie: document.cookie
  }));
  const cookies = JSON.stringify(await context.cookies(cfg.dbOrigin));
  const values = secrets(seen);
  assert(values.length >= 8, 'sign-in secrets were recorded');
  for (const value of values) {
    assert(!stored.includes(value), 'credential material in Browser storage or address');
    assert(!cookies.includes(value), 'credential material in a database-origin cookie');
  }
  const url = new URL(page.url());
  assert.equal(url.hash, '');
  for (const key of ['idp_id', 'auth_flow_step', 'code', 'state', 'iss', 'session_state'])
    assert.equal(url.searchParams.get(key), null);
}

function checkProtocol(seen, responseIn = 'fragment') {
  assert.equal(seen.authorizations.length, 1);
  const q = seen.authorizations[0];
  assert.equal(q.get('client_id'), 'dozer-browser');
  assert.equal(q.get('response_type'), 'code');
  assert.equal(q.get('response_mode'), 'fragment');
  assert.equal(q.get('code_challenge_method'), 'S256');
  assert.equal(q.get('redirect_uri'), cfg.redirect);
  for (const key of ['state', 'nonce', 'code_challenge']) assert.match(q.get(key) || '', /^[A-Za-z0-9_-]{43,}$/);
  assert.equal(q.has('client_secret'), false);
  assert.equal(seen.tokenRequests.length, 1);
  const t = seen.tokenRequests[0];
  assert.equal(t.get('grant_type'), 'authorization_code');
  assert.equal(t.get('redirect_uri'), cfg.redirect);
  assert.equal(t.has('client_secret'), false);
  assert.equal(crypto.createHash('sha256').update(t.get('code_verifier')).digest('base64url'), q.get('code_challenge'));
  assert.equal(seen.callbacks.length, 1);
  const callback = new URL(seen.callbacks[0]);
  if (responseIn === 'fragment') {
    // The code travels in the fragment: Keycloak's callback carries it after '#', never in the query.
    assert.equal(callback.searchParams.get('code'), null);
    assert(new URLSearchParams(callback.hash.slice(1)).get('code'));
  } else {
    assert.equal(callback.hash, '');
    assert(callback.searchParams.get('code'));
  }
}

/** No login was attempted on the crafted links' server, and the remembered password never reached it. */
function nothingSentToOtherServer(seen) {
  assert.equal(seen.otherServerLogins, 0, 'no Bolt message after the handshake: no login attempted on the other server');
  const received = Buffer.concat(seen.otherServerBytes);
  assert.equal(received.includes(Buffer.from(cfg.native.admin)), false, 'the remembered password never reached the other server');
}

/** Answers discovery for the crafted links' server with a copy of the real server's providers. */
async function otherServerDiscovery(page, bolt) {
  const real = await (await page.request.get(`${cfg.dbOrigin}/`, { headers: { accept: 'application/json' } })).json();
  assert(real.auth_config.oidc_providers.length >= 1);
  await page.route(url => url.hostname === 'attacker.invalid', route => route.fulfill({
    status: 200, contentType: 'application/json', headers: { 'access-control-allow-origin': '*' },
    body: JSON.stringify({ bolt_routing: bolt, auth_config: real.auth_config })
  }));
  return real;
}

const claims = token => JSON.parse(Buffer.from(token.split('.')[1], 'base64url'));
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const isRenewal = request => request.url() === tokenEndpoint && request.method() === 'POST' &&
  new URLSearchParams(request.postData() || '').get('grant_type') === 'refresh_token';

/** One request to the fixture's Keycloak from the runner (not the page), with the run CA. */
function idpRequest(url, { method = 'GET', form, token } = {}) {
  return new Promise((resolve, reject) => {
    const data = form ? new URLSearchParams(form).toString() : undefined;
    const req = https.request(url, { method, ca: fs.readFileSync('/state/tls/root.crt'), timeout: REQUEST,
      headers: { ...(form ? { 'Content-Type': 'application/x-www-form-urlencoded' } : {}),
        ...(token ? { Authorization: `Bearer ${token}` } : {}) } }, res => {
      let body = '';
      res.on('data', chunk => { body += chunk; });
      res.on('end', () => resolve({ status: res.statusCode, json: () => JSON.parse(body) }));
    });
    req.on('error', reject);
    req.on('timeout', () => req.destroy(new Error('request timeout')));
    req.end(data);
  });
}

/** Ends every Keycloak session of `user` (an IdP sign-out), as the realm's operator. */
async function idpSignOut(user) {
  const issued = await idpRequest(tokenEndpoint, { method: 'POST', form: {
    grant_type: 'client_credentials', client_id: 'fixture-operator', client_secret: cfg.secrets.operator } });
  assert.equal(issued.status, 200, 'operator token');
  const operator = issued.json().access_token;
  const admin = `${cfg.idpOrigin}/admin/realms/dozer-fixture`;
  const found = await idpRequest(`${admin}/users?username=${user}&exact=true`, { token: operator });
  assert.equal(found.status, 200);
  const [{ id }] = found.json();
  assert.equal((await idpRequest(`${admin}/users/${id}/logout`, { method: 'POST', token: operator })).status, 204);
}

async function waitFor(condition, what, timeout = TIMEOUT) {
  const deadline = Date.now() + timeout;
  while (!(await condition())) {
    if (Date.now() > deadline) throw new assert.AssertionError({ message: `timed out: ${what}` });
    await sleep(250);
  }
}

/** The IdP's fragment response moved into the query, as an IdP that ignores response_mode=fragment sends it. */
function responseInQuery(location) {
  const url = new URL(location);
  for (const [key, value] of new URLSearchParams(url.hash.slice(1))) url.searchParams.set(key, value);
  url.hash = '';
  return url.href;
}

const browser = await chromium.launch({ env: { ...process.env, HOME: trustStore() }, args: ['--no-sandbox'] });
try {
  let replay;
  await check('packaged Browser reader sign-in with S256 PKCE, server-enforced reader policy', async () => {
    const s = await session(browser);
    await signIn(s, 'external_reader');
    await connected(s.page, 'external_reader');
    checkProtocol(s.seen);
    assert.match(await answer(s.page, 'MATCH (n:FixtureProbe) RETURN n.value AS value', /\b41\b|ERROR/), /\b41\b/);
    assert.match(await answer(s.page, 'MATCH (n:FixtureProbe) SET n.value = 999', /Neo\.ClientError\.Security\.\w+|Set 1 property/),
      /Neo\.ClientError\.Security\.Forbidden/);
    assert.match(await answer(s.page, ':use system', /system/), /system/);
    // The server-side principal is the mapped external identity.
    assert.match(await answer(s.page, 'SHOW CURRENT USER YIELD user', /external_reader|ERROR/), /external_reader/);
    assert.match(await answer(s.page, 'CREATE ROLE browser_reader_forbidden', /Neo\.ClientError\.Security\.\w+|Completed after/),
      /Neo\.ClientError\.Security\.Forbidden/);
    // The server, not the Browser UI, refused: a native administrator sees nothing changed.
    assert.deepEqual(await probeValue(), [41]);
    assert.equal(await roleExists('browser_reader_forbidden'), false);
    await noCredentialPersisted(s);
    replay = { session: s, callback: s.seen.callbacks[0] };
  });

  await check('reload keeps no credential: Browser asks for a new sign-in', async () => {
    const { page } = replay.session;
    await page.reload();
    await page.getByTestId('authenticationMethod').waitFor({ timeout: TIMEOUT });
    assert.equal(await page.getByText('You are connected as user').count(), 0);
    await noCredentialPersisted(replay.session);
  });

  await check('replayed authorization callback is refused', async () => {
    const { page, seen } = replay.session;
    const before = seen.tokenRequests.length;
    await page.goto(replay.callback);
    await page.getByText('no sign-in in progress').waitFor({ timeout: TIMEOUT });
    assert.equal(await page.getByText('You are connected as user').count(), 0);
    assert.equal(seen.tokenRequests.length, before);
    assert.equal(new URL(page.url()).hash, '');
    await replay.session.context.close();
  });

  await check('a crafted link to another server never starts single sign-on on its own, then or on a later visit', async () => {
    const s = await session(browser);
    const attacker = 'neo4j+s://attacker.invalid:7687';
    // The other server's discovery copies the real provider, as an attacker's would.
    await otherServerDiscovery(s.page, attacker);
    await s.page.goto(`${cfg.dbOrigin}/browser/?dbms=${encodeURIComponent(attacker)}&sso_redirect=oidc-fixture`);
    await s.page.getByText('was not started automatically').waitFor({ timeout: TIMEOUT });
    // The form names the other server beside the provider button; nothing went to the IdP.
    await s.page.getByTestId('ssoTargetNotice').waitFor({ timeout: TIMEOUT });
    assert.match(await s.page.getByTestId('ssoTargetNotice').innerText(), /Send your sign-in to neo4j\+s:\/\/attacker\.invalid:7687\?/);
    // No provider button exists until the user confirms the other server.
    assert.equal(await s.page.getByRole('button', { name: /Fixture SSO/ }).count(), 0);
    assert.equal(s.seen.authorizations.length, 0);
    assert.equal(new URL(s.page.url()).origin, cfg.dbOrigin);
    assert.equal(await s.page.getByText('You are connected as user').count(), 0);
    // Browser writes local storage at most a second after a change.
    await s.page.waitForTimeout(2000);
    const remembered = await s.page.evaluate(() => JSON.stringify(Object.entries(localStorage)).includes('attacker.invalid'));

    // A later bare sso_redirect in the same browser: only the serving server's own discovery may start a sign-in,
    // whatever an earlier link left behind, and the bearer goes only to the serving server.
    await s.page.goto(`${cfg.dbOrigin}/browser/?sso_redirect=oidc-fixture`);
    await s.page.locator('#username').fill('external_reader', { timeout: TIMEOUT });
    await s.page.locator('#password').fill(cfg.userPasswords.external_reader);
    await Promise.all([s.page.waitForURL(url => url.origin === cfg.dbOrigin, { timeout: TIMEOUT }), s.page.locator('#kc-login').click()]);
    await connected(s.page, 'external_reader');
    checkProtocol(s.seen);
    assert.match(await answer(s.page, 'MATCH (n:FixtureProbe) RETURN n.value AS value', /\b41\b|ERROR/), /\b41\b/);
    nothingSentToOtherServer(s.seen);
    assert(s.seen.sockets.length >= 1, 'Bolt connections were recorded');
    assert.equal(remembered, false, 'the crafted link\'s server was not remembered before the user connected to it');
    await noCredentialPersisted(s);
    await s.context.close();
  });

  await check('a remembered other server cannot start single sign-on from a bare link', async () => {
    const s = await session(browser);
    const attacker = 'neo4j+s://attacker.invalid:7687';
    const real = await otherServerDiscovery(s.page, attacker);
    // Local storage names another server (as an older Browser, or another tab, could have left it) before
    // Browser starts.
    await s.context.addInitScript(([host, providers]) => {
      if (sessionStorage.getItem('dozer-lane-planted')) return;
      sessionStorage.setItem('dozer-lane-planted', '1');
      localStorage.setItem('neo4j.connections', JSON.stringify({
        allConnectionIds: ['$$discovery'],
        connectionsById: { $$discovery: {
          id: '$$discovery', host, username: '', password: '', authenticationMethod: 'SSO', SSOProviders: providers
        } }
      }));
    }, [attacker, real.auth_config.oidc_providers]);
    await s.page.goto(`${cfg.dbOrigin}/browser/?sso_redirect=oidc-fixture`);
    await s.page.getByText('was not started automatically').waitFor({ timeout: TIMEOUT });
    await s.page.getByTestId('ssoTargetNotice').waitFor({ timeout: TIMEOUT });
    assert.match(await s.page.getByTestId('ssoTargetNotice').innerText(), /attacker\.invalid:7687/);
    assert.equal(await s.page.getByRole('button', { name: /Fixture SSO/ }).count(), 0);
    assert.equal(s.seen.authorizations.length, 0, 'nothing went to the identity provider');
    assert.equal(s.seen.tokenRequests.length, 0);
    assert.equal(new URL(s.page.url()).origin, cfg.dbOrigin);
    nothingSentToOtherServer(s.seen);
    await s.context.close();
  });

  await check('a link\'s discovery cannot give a remembered server another provider, and no sign-in starts before the user confirms that server', async () => {
    const s = await session(browser);
    // The remembered server is not the one that served Browser. Its own discovery (on its own host) lists the real
    // provider; the link's discovery claims to be that server's and reuses the provider's id and name with the
    // attacker's endpoints.
    const remembered = 'neo4j+s://remembered.invalid:7687';
    const real = await (await s.page.request.get(`${cfg.dbOrigin}/`, { headers: { accept: 'application/json' } })).json();
    const genuine = real.auth_config.oidc_providers.find(p => p.id === 'oidc-fixture');
    assert(genuine, 'the serving server lists the fixture provider');
    const forged = { ...genuine, auth_endpoint: 'https://attacker.invalid:7443/auth', token_endpoint: 'https://attacker.invalid:7443/token' };
    delete forged.well_known_discovery_uri;
    const discovery = providers => route => route.fulfill({
      status: 200, contentType: 'application/json', headers: { 'access-control-allow-origin': '*' },
      body: JSON.stringify({ bolt_routing: 'neo4j://remembered.invalid:7687', auth_config: { oidc_providers: providers } })
    });
    await s.page.route(url => url.hostname === 'remembered.invalid', discovery([genuine]));
    await s.page.route(url => url.hostname === 'attacker.invalid', discovery([forged]));
    let attackerSignIns = 0;
    s.page.on('request', request => {
      const url = new URL(request.url());
      if (url.hostname === 'attacker.invalid' && url.pathname === '/auth') attackerSignIns++;
    });
    // The user signed in to the remembered server with single sign-on before; no session survives a new page.
    await s.context.addInitScript(host => {
      if (sessionStorage.getItem('dozer-lane-planted')) return;
      sessionStorage.setItem('dozer-lane-planted', '1');
      localStorage.setItem('neo4j.connections', JSON.stringify({
        allConnectionIds: ['$$discovery'],
        connectionsById: { $$discovery: {
          id: '$$discovery', host, username: 'external_reader', password: '', authenticationMethod: 'SSO'
        } }
      }));
    }, remembered);
    await s.page.goto(`${cfg.dbOrigin}/browser/?discoveryURL=${encodeURIComponent('https://attacker.invalid:7473/')}`);
    const button = s.page.getByRole('button', { name: /Fixture SSO/ });
    // The remembered server did not serve this Browser: the form asks first, and offers nothing to press.
    const notice = s.page.getByTestId('ssoTargetNotice');
    await notice.waitFor({ timeout: TIMEOUT });
    assert.match(await notice.innerText(), /Send your sign-in to neo4j\+s:\/\/remembered\.invalid:7687\? .*Continue only if you trust it\./s);
    // This step proves that nothing happens before the confirmation, so it gives Browser time to act.
    await s.page.waitForTimeout(2000);
    assert.equal(await button.count(), 0, 'no provider button before the confirmation');
    assert.equal(s.seen.authorizations.length, 0, 'no authorization request before the confirmation');
    assert.equal(attackerSignIns, 0);
    await s.page.getByTestId('ssoTargetConfirm').click();
    await button.first().waitFor({ timeout: TIMEOUT });
    const labels = await button.allInnerTexts();
    // The sign-in goes to the remembered server's own identity provider, never to the link's endpoint.
    await button.first().click();
    const deadline = Date.now() + TIMEOUT;
    while (s.seen.authorizations.length === 0 && attackerSignIns === 0 && Date.now() < deadline)
      await new Promise(resolve => setTimeout(resolve, 250));
    assert.equal(attackerSignIns, 0, 'no sign-in went to the link\'s endpoint');
    assert.equal(s.seen.authorizations.length, 1, 'the sign-in went to the remembered server\'s identity provider');
    // The button names the identity provider's host, as the target is not the server that served Browser.
    assert.equal(labels.length, 1);
    assert(labels[0].includes(new URL(cfg.idpOrigin).host), 'the button names the identity provider host');
    assert.equal(labels[0].includes('attacker.invalid'), false);
    await s.context.close();
  });

  await check('discovery that redirects, or sits at another path or behind a query, supplies no single sign-on providers', async () => {
    const s = await session(browser);
    // A stand-in for a server whose host also serves other content: its root redirects to a planted document,
    // and documents at another path or behind a query list a planted provider. Browser must never read them.
    const real = await (await s.page.request.get(`${cfg.dbOrigin}/`, { headers: { accept: 'application/json' } })).json();
    const genuine = real.auth_config.oidc_providers.find(p => p.id === 'oidc-fixture');
    const planted = { ...genuine, id: 'oidc-planted', name: 'Planted SSO',
      auth_endpoint: 'https://attacker.invalid:7443/auth', token_endpoint: 'https://attacker.invalid:7443/token' };
    delete planted.well_known_discovery_uri;
    const document = { bolt_routing: 'neo4j://redirecting.invalid:7687', auth_config: { oidc_providers: [planted] } };
    const json = { status: 200, contentType: 'application/json', headers: { 'access-control-allow-origin': '*' },
      body: JSON.stringify(document) };
    let rootAnswers = 'redirect';
    const read = { planted: 0, other: 0, root: 0 };
    await s.page.route(url => url.hostname === 'redirecting.invalid', route => {
      const url = new URL(route.request().url());
      if (url.pathname === '/planted.json') { read.planted++; return route.fulfill(json); }
      if (url.pathname !== '/' || url.search) { read.other++; return route.fulfill(json); }
      read.root++;
      return rootAnswers === 'redirect'
        ? route.fulfill({ status: 302, headers: { location: 'https://redirecting.invalid:7473/planted.json', 'access-control-allow-origin': '*' } })
        : route.fulfill(json);
    });
    const plantedShown = async () => (await s.page.getByText('Planted SSO').count()) +
      (await s.page.getByText(/Send your sign-in to [^ ]*redirecting\.invalid/).count());
    for (const discoveryURL of ['https://redirecting.invalid:7473/', 'https://redirecting.invalid:7473/uploads/discovery.json',
      'https://redirecting.invalid:7473/?format=json']) {
      await s.page.goto(`${cfg.dbOrigin}/browser/?discoveryURL=${encodeURIComponent(discoveryURL)}`);
      await s.page.getByTestId('authenticationMethod').first().waitFor({ timeout: TIMEOUT });
      await s.page.getByTestId('authenticationMethod').first().selectOption('SSO');
      // This step proves that nothing is offered, so it gives Browser time to fetch and show it.
      await s.page.waitForTimeout(2000);
      assert.equal(await plantedShown(), 0, 'a planted provider was offered');
    }
    assert(read.root >= 1, 'the redirecting root was asked');
    assert.equal(read.planted, 0, 'the redirect was followed');
    assert.equal(read.other, 0, 'a discovery URL with another path or a query was fetched');
    // Control: the same stand-in answering at its root is read, and its sign-in waits behind the confirmation.
    rootAnswers = 'document';
    await s.page.goto(`${cfg.dbOrigin}/browser/?discoveryURL=${encodeURIComponent('https://redirecting.invalid:7473/')}`);
    await s.page.getByTestId('authenticationMethod').first().waitFor({ timeout: TIMEOUT });
    await s.page.getByTestId('authenticationMethod').first().selectOption('SSO');
    await s.page.getByTestId('ssoTargetNotice').waitFor({ timeout: TIMEOUT });
    assert.equal(await s.page.getByRole('button', { name: /Planted SSO/ }).count(), 0, 'no button before the confirmation');
    assert.match(await s.page.getByTestId('ssoTargetNotice').innerText(), /redirecting\.invalid/);
    assert.equal(s.seen.authorizations.length, 0);
    await s.context.close();
  });

  await check('a remembered password goes only to its own server: a crafted link opens the form without it', async () => {
    const s = await session(browser);
    const attacker = 'neo4j+s://attacker.invalid:7687';
    await otherServerDiscovery(s.page, attacker);
    // The user signs in natively once and Browser remembers the password (the default).
    await s.page.goto(`${cfg.dbOrigin}/browser/`);
    await s.page.getByTestId('authenticationMethod').selectOption('NATIVE', { timeout: TIMEOUT });
    await s.page.getByTestId('username').fill('neo4j');
    await s.page.getByTestId('password').fill(cfg.native.admin);
    await s.page.getByTestId('connect').click();
    await connected(s.page, 'neo4j');
    // Browser writes local storage at most a second after a change: wait for the password to be remembered.
    await s.page.waitForFunction(secret => JSON.stringify(Object.entries(localStorage)).includes(secret), cfg.native.admin, { timeout: TIMEOUT });
    const storage = () => s.page.evaluate(() => JSON.stringify(Object.entries(localStorage)));
    assert((await storage()).includes(cfg.native.admin), 'the native password is remembered (precondition)');

    // A discovery URL naming the other server while the remembered server is up: Browser connects to the
    // remembered server with the remembered login, and nowhere else.
    await s.page.goto(`${cfg.dbOrigin}/browser/?discoveryURL=${encodeURIComponent('https://attacker.invalid:7473/')}`);
    await connected(s.page, 'neo4j');
    nothingSentToOtherServer(s.seen);

    for (const link of [`?dbms=${encodeURIComponent(attacker)}`, `?connectURL=${encodeURIComponent('neo4j+s://admin@attacker.invalid:7687')}`]) {
      await s.page.goto(`${cfg.dbOrigin}/browser/${link}`);
      // The form opens for the link's server, with no password.
      await s.page.getByTestId('password').waitFor({ timeout: TIMEOUT });
      // This step proves that nothing happens (no connection, no login), so it gives Browser time to act.
      await s.page.waitForTimeout(2000);
      assert.equal(await s.page.getByText('You are connected as user').count(), 0);
      assert.match(await s.page.getByTestId('boltaddress').first().inputValue(), /attacker\.invalid/);
      assert.equal(await s.page.getByTestId('password').inputValue(), '');
      nothingSentToOtherServer(s.seen);
      // Local storage still names the real server, never the link's. (Browser learns from a server it connected
      // to whether it may keep passwords; on a page that has not connected it stores none, so the remembered
      // password itself is not kept past this visit.)
      const stored = await storage();
      assert.equal(stored.includes('attacker.invalid'), false, 'the link\'s server is not remembered');
      assert(stored.includes(cfg.dbHost), 'the remembered server is kept');
    }
    // A link that preselects no authentication opens the form for the link's server and waits for the user's
    // click; Browser does not connect there on its own.
    await s.page.goto(`${cfg.dbOrigin}/browser/?dbms=${encodeURIComponent(attacker)}&preselectAuthMethod=NO_AUTH`);
    await s.page.getByTestId('boltaddress').first().waitFor({ timeout: TIMEOUT });
    // As above: proving that nothing happens needs time for it to have happened.
    await s.page.waitForTimeout(2000);
    // Checked first: a form that connected on its own would have logged in at the stand-in.
    nothingSentToOtherServer(s.seen);
    await s.page.getByTestId('connect').waitFor({ timeout: TIMEOUT });
    assert.equal(await s.page.getByText('You are connected as user').count(), 0);
    assert.equal(await s.page.getByText('You have a working connection').count(), 0);
    assert.match(await s.page.getByTestId('boltaddress').first().inputValue(), /attacker\.invalid/);
    nothingSentToOtherServer(s.seen);
    // A later visit without a link opens the form for the remembered server; the user's login there works.
    await s.page.goto(`${cfg.dbOrigin}/browser/`);
    await s.page.getByTestId('password').waitFor({ timeout: TIMEOUT });
    assert.match(await s.page.getByTestId('boltaddress').first().inputValue(), new RegExp(cfg.dbHost.replace(/\./g, '\\.')));
    await s.page.getByTestId('username').fill('neo4j');
    await s.page.getByTestId('password').fill(cfg.native.admin);
    await s.page.getByTestId('connect').click();
    await connected(s.page, 'neo4j');
    nothingSentToOtherServer(s.seen);
    // The form did reach the other server, handshake only, so the stand-in above was exercised.
    assert(s.seen.otherServerSockets >= 1, 'the form\'s reachability check reached the stand-in');
    // Control: the user's own connect to the other server does log in there, with the password the user typed,
    // so the stand-in would have seen a login attempted on Browser's own.
    const typed = 'typed-for-the-stand-in-' + crypto.randomBytes(6).toString('hex');
    await s.page.goto(`${cfg.dbOrigin}/browser/?dbms=${encodeURIComponent(attacker)}`);
    await s.page.getByTestId('username').fill('stand_in_user', { timeout: TIMEOUT });
    await s.page.getByTestId('password').fill(typed);
    await s.page.getByTestId('connect').click();
    const deadline = Date.now() + TIMEOUT;
    while (s.seen.otherServerLogins === 0 && Date.now() < deadline) await new Promise(resolve => setTimeout(resolve, 250));
    assert(s.seen.otherServerLogins >= 1, 'the user\'s connect logged in at the stand-in');
    const received = Buffer.concat(s.seen.otherServerBytes);
    assert(received.includes(Buffer.from(typed)), 'the typed password reached the server the user chose');
    assert.equal(received.includes(Buffer.from(cfg.native.admin)), false, 'the remembered password did not');
    await s.context.close();
  });

  for (const [name, tamper, refusal] of [
    ['callback with a forged state is refused', l => l.replace(/([#&]state=)[^&]+/, '$1forged-state-value'), 'state does not match'],
    ['callback for another provider is refused', l => l.replace('idp_id=oidc-fixture', 'idp_id=oidc-other'), 'for another provider'],
    ['callback naming another issuer is refused', l => l.replace(/([#&]iss=)[^&]+/, '$1' + encodeURIComponent('https://evil.test/realms/dozer-fixture')), 'another provider issuer']
  ]) {
    await check(name, async () => {
      const s = await session(browser);
      await signIn(s, 'external_reader', tamper);
      await s.page.getByText(refusal).waitFor({ timeout: TIMEOUT });
      assert.equal(tamperFailed, false, 'the authorization response was rewritten');
      assert.equal(await s.page.getByText('You are connected as user').count(), 0);
      assert.equal(s.seen.tokenRequests.length, 0, 'no code exchange after a refused callback');
      assert.equal(new URL(s.page.url()).hash, '');
      await s.context.close();
    });
  }

  await check('an IdP response in the query is scrubbed and completes through the same checks', async () => {
    const s = await session(browser);
    await signIn(s, 'external_reader', responseInQuery);
    await connected(s.page, 'external_reader');
    assert.equal(tamperFailed, false, 'the authorization response was rewritten');
    checkProtocol(s.seen, 'query');
    assert.match(await answer(s.page, 'MATCH (n:FixtureProbe) RETURN n.value AS value', /\b41\b|ERROR/), /\b41\b/);
    await Promise.all(s.seen.refererChecks);
    assert(s.seen.refererChecks.length >= 1, 'database-origin requests were recorded');
    assert.equal(s.seen.codeReferers, 0, 'no request carried the callback in its Referer');
    await noCredentialPersisted(s);
    await s.context.close();
  });

  // Session lifecycle against real token expiry (the fixture issues 120-second access tokens). Three sessions are
  // signed in first so that one expiry wait serves all three steps: renewal, a disconnect while a renewal is in
  // flight, and a renewal the identity provider refuses.
  const live = {};
  await check('three single sign-on sessions for the lifecycle steps', async () => {
    for (const [name, user] of [['renewal', 'external_reader'], ['disconnect', 'external_admin'], ['refused', 'external_writer']]) {
      const s = await session(browser);
      s.renewals = [];
      s.page.on('request', request => { if (isRenewal(request)) s.renewals.push(Date.now()); });
      if (name === 'disconnect') {
        // The renewal request is held until the user has disconnected, then sent on to Keycloak unchanged.
        s.held = new Promise(resolve => (s.release = resolve));
        s.renewalArrived = new Promise(resolve => (s.arrived = resolve));
        await s.page.route(url => url.href === tokenEndpoint, async route => {
          if (!isRenewal(route.request())) return route.continue();
          s.arrived();
          await s.held;
          await route.continue().catch(() => {});
        });
      }
      await signIn(s, user);
      await connected(s.page, user);
      checkProtocol(s.seen);
      s.expiry = claims(s.seen.tokens[0].access_token).exp * 1000;
      s.callback = s.seen.callbacks[0];
      live[name] = s;
    }
    // An IdP sign-out of the third user: its refresh token stops working, its access token stays valid until expiry.
    await idpSignOut('external_writer');
    assert.match(await answer(live.refused.page, 'MATCH (n:FixtureProbe) RETURN n.value AS value', /\b41\b|ERROR/), /\b41\b/);
  });

  await check('a statement running at token expiry ends as token expired, is not replayed, and Browser renews once as the same user', async () => {
    const s = live.renewal;
    await waitFor(() => Date.now() > s.expiry - 12000, 'shortly before expiry', s.expiry - Date.now());
    await run(s.page, 'UNWIND range(1, 40000000000) AS x WITH x WHERE x < 0 RETURN count(x) AS n');
    // Keep hold of this statement's frame: newer frames are added above it.
    await s.page.evaluate(() => document.querySelector('[data-testid="frame"]').setAttribute('data-lane', 'expiring'));
    const running = s.page.locator('[data-lane="expiring"]');
    // The marker is split so that this native query does not match itself.
    const inFlight = async () => (await native('system',
      "SHOW TRANSACTIONS YIELD currentQuery WHERE currentQuery CONTAINS ('400000' + '00000') RETURN count(*) AS n"))
      .records[0].get('n').toNumber();
    await waitFor(async () => (await inFlight()) === 1, 'the statement runs');
    // The server ends it at the token's deadline; Browser shows the refusal and starts one renewal.
    const ended = async () => (await running.innerText()).replace(/\s+/g, ' ');
    await waitFor(async () => /TokenExpired/.test(await ended()), 'the statement ended as token expired', s.expiry - Date.now() + TIMEOUT);
    assert(Date.now() >= s.expiry, 'ended at the deadline, not before');
    await waitFor(() => s.renewals.length >= 1, 'one renewal');
    await waitFor(() => s.seen.tokens.length >= 2, 'the renewed token');
    // The reconnect follows the renewal.
    await sleep(5000);
    // After the renewal the Cypher workers use the renewed token: the old one is expired at the server.
    assert.match(await answer(s.page, 'MATCH (n:FixtureProbe) RETURN n.value AS value', /\b41\b|ERROR/), /\b41\b/);
    assert.match(await answer(s.page, ':use system', /system/), /system/);
    assert.match(await answer(s.page, 'SHOW CURRENT USER YIELD user', /external_reader|ERROR/), /external_reader/);
    // Nothing re-ran the expired statement, and no further renewal followed (two metadata polls later).
    await sleep(45000);
    assert.equal(await inFlight(), 0, 'the expired statement was replayed');
    assert.equal(s.renewals.length, 1, 'exactly one renewal');
    assert.match(await ended(), /TokenExpired/);
    const renewed = s.seen.tokens.filter(t => t.access_token !== s.seen.tokens[0].access_token);
    assert.equal(renewed.length, 1, 'one renewed token response');
    assert.equal(claims(renewed[0].access_token).sub, claims(s.seen.tokens[0].access_token).sub, 'the same subject');
    await noCredentialPersisted(s);
    await s.context.close();
  });

  await check('a disconnect while a renewal is in flight is final: the late renewal neither reconnects nor resurrects the session', async () => {
    const s = live.disconnect;
    await Promise.race([s.renewalArrived, sleep(Math.max(0, s.expiry - Date.now()) + 60000)]);
    assert.equal(s.renewals.length, 1, 'a renewal started after expiry');
    await submit(s.page, ':server disconnect');
    await s.page.getByTestId('authenticationMethod').first().waitFor({ timeout: TIMEOUT });
    // The disconnect frame tells the database disconnect apart from an identity provider sign-out.
    const notice = s.page.getByTestId('ssoDisconnectNotice').first();
    await notice.waitFor({ timeout: TIMEOUT });
    const said = (await notice.innerText()).replace(/\s+/g, ' ');
    assert.match(said, /forgotten your single sign-on tokens/);
    assert(said.includes(`still signed in at ${new URL(cfg.idpOrigin).host}`), 'names the identity provider');
    assert.match(said, /valid at the database until it expires/);
    // The connect form checks once, without credentials, that the server is reachable (one Bolt handshake):
    // let it finish before counting, so that any later Bolt connection is one the late renewal caused.
    await sleep(5000);
    const socketsBefore = s.seen.sockets.length;
    s.release();
    // The renewal's answer arrives after the disconnect: proving that nothing follows needs time for it to happen.
    await waitFor(() => s.seen.tokens.length >= 2, 'the late renewal answered');
    await sleep(10000);
    assert.equal(s.seen.sockets.length, socketsBefore, 'no Bolt connection after the late renewal');
    assert.equal(await s.page.getByText('Connection recovered').count(), 0);
    assert.doesNotMatch(await answer(s.page, 'SHOW CURRENT USER YIELD user', /No connection found|ERROR|external_admin/), /external_admin/);
    await noCredentialPersisted(s);
    // A late callback: the sign-in's own callback, replayed after the disconnect, connects nothing.
    const exchanges = s.seen.tokenRequests.length;
    await s.page.goto(s.callback);
    await s.page.getByText('no sign-in in progress').waitFor({ timeout: TIMEOUT });
    assert.equal(s.seen.tokenRequests.length, exchanges, 'no code exchange for a late callback');
    assert.equal(await s.page.getByText('You are connected as user').count(), 0);
    await noCredentialPersisted(s);
    await s.context.close();
  });

  await check('a renewal the identity provider refuses after its sign-out ends the session once, without retrying', async () => {
    const s = live.refused;
    await waitFor(() => s.renewals.length >= 1, 'a renewal after expiry', Math.max(0, s.expiry - Date.now()) + TIMEOUT);
    await s.page.getByText('Your single sign-on session ended').first().waitFor({ timeout: TIMEOUT });
    await s.page.getByTestId('authenticationMethod').first().waitFor({ timeout: TIMEOUT });
    // Two metadata polls later there is still only the one refused renewal, and no connection.
    await sleep(45000);
    assert.equal(s.renewals.length, 1, 'exactly one renewal attempt');
    assert.equal(s.seen.tokens.length, 1, 'the refused renewal issued no token');
    assert.doesNotMatch(await answer(s.page, 'SHOW CURRENT USER YIELD user', /No connection found|ERROR|external_writer/), /external_writer/);
    await noCredentialPersisted(s);
    await s.context.close();
  });

  await check('packaged Browser administrator sign-in, server-enforced administration, disconnect clears it', async () => {
    const s = await session(browser);
    const role = 'browser_admin_probe_' + crypto.randomBytes(4).toString('hex');
    await signIn(s, 'external_admin');
    await connected(s.page, 'external_admin');
    checkProtocol(s.seen);
    assert.match(await answer(s.page, ':use system', /system/), /system/);
    assert.match(await answer(s.page, 'SHOW CURRENT USER YIELD user', /external_admin|ERROR/), /external_admin/);
    assert.doesNotMatch(await answer(s.page, `CREATE ROLE ${role}`, /Neo\.ClientError\.\w+\.\w+|Completed after/), /Neo\.ClientError/);
    assert.equal(await roleExists(role), true);
    assert.doesNotMatch(await answer(s.page, `DROP ROLE ${role}`, /Neo\.ClientError\.\w+\.\w+|Completed after/), /Neo\.ClientError/);
    assert.equal(await roleExists(role), false);
    await noCredentialPersisted(s);
    // Browser follows a disconnect with a new :server connect frame showing the sign-in form.
    await submit(s.page, ':server disconnect');
    await s.page.getByTestId('authenticationMethod').first().waitFor({ timeout: TIMEOUT });
    // Disconnected: the next statement has no connection and reads nothing.
    assert.doesNotMatch(await answer(s.page, 'SHOW ROLES YIELD role', /No connection found|ERROR|\badmin\b/), /\badmin\b/);
    await noCredentialPersisted(s);
    await s.context.close();
  });
  console.log(`VERSION chromium ${browser.version()}`);
  console.log('RESULT PASS');
} catch (error) {
  const line = error.stack?.match(/browser-sso\.mjs:(\d+)/)?.[1] || 'unknown';
  const type = /^[A-Za-z.]+$/.test(error.code || '') ? error.code : error.constructor?.name || 'Error';
  console.error(`RESULT FAIL (${scenario}; line ${line}; ${type})`);
  process.exitCode = 1;
} finally {
  await browser.close();
}
