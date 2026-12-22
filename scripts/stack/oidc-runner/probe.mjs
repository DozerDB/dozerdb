/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import assert from 'node:assert/strict';
import fs from 'node:fs';
import https from 'node:https';
import crypto from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { chromium } from 'playwright';
import neo4j from 'neo4j-driver';
import { requestLimitSeconds } from './wait_limit.mjs';

// One request, connection or driver connect takes the request limit of the run (half its wait limit).
const REQUEST = requestLimitSeconds() * 1000;
const cfg = JSON.parse(fs.readFileSync('/state/private.json'));
const ca = fs.readFileSync('/state/tls/root.crt');
const issuer = `${cfg.idpOrigin}/realms/dozer-fixture`;
const evidencePath = process.argv[process.argv.indexOf('--evidence') + 1];
assert.match(evidencePath || '', /^\/state\/probes\/[a-f0-9]{32}\.json$/);
const evidence = {};
const results = [];
const negotiatedProtocols = new Set();
function persist(status, diagnostic) {
  Object.assign(evidence, { status, scenario, results, negotiatedProtocols: [...negotiatedProtocols].sort() });
  if (diagnostic) evidence.diagnostic = diagnostic;
  if (status !== 'RUNNING') evidence.finishedAt = new Date().toISOString();
  // Replace atomically so interruption never turns a partial write into passing evidence.
  fs.writeFileSync(evidencePath + '.tmp', JSON.stringify(evidence, null, 2), { mode: 0o600 });
  fs.renameSync(evidencePath + '.tmp', evidencePath);
}
let scenario = 'initialization';
let chromiumVersion;
const javascriptDriverVersion = JSON.parse(fs.readFileSync('/runner/node_modules/neo4j-driver/package.json')).version;
assert.equal(javascriptDriverVersion, '6.3.0');
async function check(name, operation) {
  scenario = name;
  persist('RUNNING');
  await operation();
  results.push(name);
  persist('RUNNING');
  console.log(`PASS ${name}`);
}
function request(url, { method = 'GET', form, json, token, trusted = true } = {}) {
  return new Promise((resolve, reject) => {
    const data = form ? new URLSearchParams(form).toString() : json ? JSON.stringify(json) : undefined;
    const req = https.request(url, { method, ca: trusted ? ca : undefined, timeout: REQUEST,
      headers: { ...(form ? { 'Content-Type': 'application/x-www-form-urlencoded' } : {}),
        ...(json ? { 'Content-Type': 'application/json' } : {}),
        ...(token ? { Authorization: `Bearer ${token}` } : {}) } }, res => {
      let body = '';
      res.on('data', chunk => { body += chunk; if (body.length > 1048576) req.destroy(new Error('bounded response')); });
      res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, body, json: () => JSON.parse(body) }));
    });
    req.on('error', reject);
    req.on('timeout', () => req.destroy(new Error('request timeout')));
    req.end(data);
  });
}
async function issue(client, secret) {
  const response = await request(`${issuer}/protocol/openid-connect/token`, {
    method: 'POST', form: { grant_type: 'client_credentials', client_id: client, client_secret: secret }
  });
  assert.equal(response.status, 200, 'client credentials issuance');
  return response.json();
}
async function query(user, password, database, cypher, params = {}) {
  return authenticatedQuery(neo4j.auth.basic(user, password), database, cypher, params);
}
async function authenticatedQuery(auth, database, cypher, params = {}) {
  const driver = neo4j.driver(`bolt://${cfg.dbHost}:${cfg.boltPort}`, auth, {
    encrypted: 'ENCRYPTION_ON', trust: 'TRUST_CUSTOM_CA_SIGNED_CERTIFICATES',
    trustedCertificates: ['/state/tls/root.crt'], maxTransactionRetryTime: 0,
    connectionTimeout: REQUEST, connectionAcquisitionTimeout: REQUEST + 5000
  });
  const session = driver.session({ database });
  try {
    const result = await session.run(cypher, params);
    const protocol = String(result.summary.server.protocolVersion);
    assert.match(protocol, /^[0-9]+\.[0-9]+$/);
    negotiatedProtocols.add(protocol);
    return result;
  }
  finally { await session.close(); await driver.close(); }
}
async function bearerPolicy(token) {
  const auth = neo4j.auth.bearer(token);
  const query = (database, cypher) => authenticatedQuery(auth, database, cypher);
  assert.equal((await query('neo4j', 'MATCH (n:FixtureProbe) RETURN n.value AS value')).records[0].get('value').toNumber(), 41);
  for (const [database, statement] of [['neo4j', 'MATCH (n:FixtureProbe) SET n.value = 999'],
    ['system', 'CREATE ROLE oidc_forbidden_role'], ['system', 'CREATE USER oidc_forbidden_user SET PASSWORD "test-only-canary-123"']]) {
    let denied = false;
    try { await query(database, statement); }
    catch (error) { assert.equal(error.code, 'Neo.ClientError.Security.Forbidden'); denied = true; }
    assert(denied, 'OIDC forbidden operation succeeded');
  }
  assert.equal((await admin('neo4j', 'MATCH (n:FixtureProbe) RETURN n.value AS value')).records[0].get('value').toNumber(), 41);
  assert.equal((await admin('system', 'SHOW ROLES YIELD role WHERE role = "oidc_forbidden_role" RETURN role')).records.length, 0);
}
// A refusal is evidence only when it is a security error; the message itself is never printed.
async function refused(auth, guidance) {
  await assert.rejects(() => authenticatedQuery(auth, 'neo4j', 'RETURN 1'), error =>
    /^Neo\.ClientError\.Security\./.test(error.code || '') && (!guidance || guidance.test(error.message || '')));
}
async function explicitDispatch(token) {
  const selected = await authenticatedQuery(neo4j.auth.custom('', token, 'oidc-fixture', 'bearer'), 'neo4j',
    'MATCH (n:FixtureProbe) RETURN n.value AS value');
  assert.equal(selected.records[0].get('value').toNumber(), 41);
  // An unknown provider or the native realm never receives the bearer, and nothing falls back.
  await refused(neo4j.auth.custom('', token, 'oidc-unknown', 'bearer'));
  await refused(neo4j.auth.custom('', token, 'native', 'bearer'));
}
const admin = (database, statement, params) => query('neo4j', cfg.native.admin, database, statement, params);
async function forbidden(user, database, statement) {
  let denied = false;
  try { await query(user, cfg.native[user], database, statement); }
  catch (error) { assert.match(error.code || '', /^Neo\.ClientError\.Security\./, 'authorization error'); denied = true; }
  assert(denied, 'forbidden operation succeeded');
}
async function nativeSeed() {
  for (const [user, role] of [['native_reader', 'reader'], ['native_writer', 'editor']]) {
    await admin('system', `CREATE USER ${user} SET PASSWORD $password CHANGE NOT REQUIRED`, { password: cfg.native[user] });
    await admin('system', `GRANT ROLE ${role} TO ${user}`);
  }
  await admin('neo4j', 'CREATE (:FixtureProbe {value: 41})');
}
async function nativeCheck() {
  const value = async () => (await admin('neo4j', 'MATCH (n:FixtureProbe) RETURN n.value AS value')).records.map(r => r.get('value').toNumber());
  assert.deepEqual(await value(), [41]);
  const rows = await query('native_reader', cfg.native.native_reader, 'neo4j', 'MATCH (n:FixtureProbe) RETURN n.value AS value');
  assert.equal(rows.records[0].get('value').toNumber(), 41);
  await forbidden('native_reader', 'neo4j', 'MATCH (n:FixtureProbe) SET n.value = 999');
  assert.deepEqual(await value(), [41]);
  await query('native_writer', cfg.native.native_writer, 'neo4j', 'MATCH (n:FixtureProbe) SET n.value = 42');
  assert.deepEqual(await value(), [42]);
  await query('native_writer', cfg.native.native_writer, 'neo4j', 'MATCH (n:FixtureProbe) SET n.value = 41');
  await forbidden('native_writer', 'system', 'CREATE ROLE forbidden_fixture_role');
  const roles = await admin('system', 'SHOW ROLES YIELD role WHERE role = "forbidden_fixture_role" RETURN role');
  assert.equal(roles.records.length, 0);
  assert.deepEqual(await value(), [41]);
}
async function tokenCheck(token, groups) {
  const [header64, claims64, sig64] = token.split('.');
  const header = JSON.parse(Buffer.from(header64, 'base64url'));
  const claims = JSON.parse(Buffer.from(claims64, 'base64url'));
  const jwks = (await request(`${issuer}/protocol/openid-connect/certs`)).json();
  const keys = jwks.keys.filter(k => k.kid === header.kid && k.alg === 'RS256' && k.use === 'sig');
  assert.equal(keys.length, 1);
  assert.equal(header.alg, 'RS256');
  assert.equal(header.typ, 'at+jwt');
  assert(crypto.verify('RSA-SHA256', Buffer.from(`${header64}.${claims64}`),
    crypto.createPublicKey({ key: keys[0], format: 'jwk' }), Buffer.from(sig64, 'base64url')));
  assert.equal(claims.iss, issuer);
  assert([claims.aud].flat().includes('dozerdb'));
  assert.equal(claims.typ, 'Bearer');
  assert.equal(typeof claims.sub, 'string');
  assert(claims.sub.length > 0);
  assert.deepEqual(claims.groups.sort(), groups.sort());
  assert(claims.exp > Date.now() / 1000 && claims.exp - claims.iat <= 120);
}
async function realmCheck() {
  const operator = await issue('fixture-operator', cfg.secrets.operator);
  const base = `${cfg.idpOrigin}/admin/realms/dozer-fixture`;
  const get = async path => {
    const response = await request(base + path, { token: operator.access_token });
    assert.equal(response.status, 200, 'realm readback'); return response.json();
  };
  const realm = await get('');
  assert.equal(realm.attributes['dozer.fixture.hash'], cfg.fixtureHash);
  const clients = await get('/clients');
  const inventory = await get('/users?max=100');
  assert.deepEqual(inventory.map(user => user.username).sort(),
    Object.keys(cfg.identities).sort());
  const browser = clients.find(c => c.clientId === 'dozer-browser');
  assert(browser.publicClient && browser.standardFlowEnabled && !browser.directAccessGrantsEnabled && !browser.implicitFlowEnabled);
  assert.equal(browser.attributes['pkce.code.challenge.method'], 'S256');
  assert.deepEqual(browser.redirectUris, [cfg.redirect]);
  assert.deepEqual(browser.webOrigins, [cfg.dbOrigin]);
  for (const [name, groups] of Object.entries(cfg.identities)) {
    const users = await get(`/users?username=${encodeURIComponent(name)}&exact=true`);
    assert.equal(users.length, 1);
    assert.equal(users[0].enabled, name !== 'disabled');
    const memberships = await get(`/users/${users[0].id}/groups`);
    assert.deepEqual(memberships.map(g => g.path).sort(), groups.map(g => '/' + g).sort());
  }
  const service = clients.find(c => c.clientId === 'dozer-service');
  assert(!service.publicClient && service.serviceAccountsEnabled && !service.standardFlowEnabled);
  assert(!service.directAccessGrantsEnabled && !service.implicitFlowEnabled);
  assert.equal(service.attributes['access.token.header.type.rfc9068'], 'true');
  const account = await get(`/clients/${service.id}/service-account-user`);
  assert.deepEqual((await get(`/users/${account.id}/groups`)).map(g => g.path), ['/db-service']);
  const opClaims = JSON.parse(Buffer.from(operator.access_token.split('.')[1], 'base64url'));
  assert(![opClaims.aud].flat().includes('dozerdb'));
}
// An independent OAuth client (not the packaged Browser): a real Authorization Code + S256 PKCE exchange.
async function controlledPkce(page, user) {
  const verifier = crypto.randomBytes(48).toString('base64url');
  const state = crypto.randomBytes(24).toString('base64url');
  const nonce = crypto.randomBytes(24).toString('base64url');
  const auth = new URL(`${issuer}/protocol/openid-connect/auth`);
  auth.search = new URLSearchParams({ client_id: 'dozer-browser', redirect_uri: cfg.redirect,
    response_type: 'code', scope: 'openid', state, nonce,
    code_challenge: crypto.createHash('sha256').update(verifier).digest('base64url'), code_challenge_method: 'S256' });
  await page.goto(auth.href);
  await page.locator('#username').fill(user);
  await page.locator('#password').fill(cfg.userPasswords[user]);
  // Read the IdP's redirect itself: the packaged Browser that serves the redirect URI removes a response
  // from the address bar as soon as it starts.
  const [arrival] = await Promise.all([
    page.waitForRequest(r => r.isNavigationRequest() && r.url().startsWith(cfg.redirect + '&')),
    page.locator('#kc-login').click()
  ]);
  const callback = new URL(arrival.url());
  assert.equal(callback.searchParams.get('state'), state);
  const exchange = await request(`${issuer}/protocol/openid-connect/token`, { method: 'POST', form: {
    grant_type: 'authorization_code', client_id: 'dozer-browser', redirect_uri: cfg.redirect,
    code: callback.searchParams.get('code'), code_verifier: verifier
  } });
  assert.equal(exchange.status, 200);
  return { tokens: exchange.json(), nonce };
}
// A mapped administrator's independently acquired access token administers through a direct driver.
async function bearerAdministration(token) {
  const role = 'oidc_admin_probe_' + crypto.randomBytes(4).toString('hex');
  const auth = neo4j.auth.bearer(token);
  await authenticatedQuery(auth, 'system', `CREATE ROLE ${role}`);
  assert.equal((await admin('system', 'SHOW ROLES YIELD role WHERE role = $role RETURN role', { role })).records.length, 1);
  await authenticatedQuery(auth, 'system', `DROP ROLE ${role}`);
  assert.equal((await admin('system', 'SHOW ROLES YIELD role WHERE role = $role RETURN role', { role })).records.length, 0);
  const user = (await authenticatedQuery(auth, 'system', 'SHOW CURRENT USER YIELD user')).records[0].get('user');
  // An identity linked to no local user acts under its provider-qualified name.
  assert.equal(user, 'oidc-fixture:external_admin');
}
async function browserCheck() {
  const home = '/tmp/fixture-browser-home';
  for (const path of ['.pki/nssdb', '.local/share/pki/nssdb']) {
    fs.mkdirSync(`${home}/${path}`, { recursive: true });
    execFileSync('certutil', ['-N', '-d', `sql:${home}/${path}`, '--empty-password']);
    execFileSync('certutil', ['-A', '-d', `sql:${home}/${path}`, '-n', 'dozer-fixture', '-t', 'C,,', '-i', '/state/tls/root.crt']);
  }
  const browser = await chromium.launch({ env: { ...process.env, HOME: home }, args: ['--no-sandbox'] });
  try {
    chromiumVersion = browser.version();
    const context = await browser.newContext();
    const page = await context.newPage();
    const response = await page.goto(`${cfg.dbOrigin}/browser/`);
    assert.equal(response.status(), 200);
    assert.match(await page.title(), /Dozer|Neo4j|Browser/i);
    const { tokens, nonce } = await controlledPkce(page, 'external_reader');
    await tokenCheck(tokens.access_token, ['/db-reader']);
    const id = JSON.parse(Buffer.from(tokens.id_token.split('.')[1], 'base64url'));
    assert.equal(id.nonce, nonce);
    assert.equal(id.aud, 'dozer-browser');
    assert(![id.aud].flat().includes('dozerdb'));
    await bearerPolicy(tokens.access_token);
    await explicitDispatch(tokens.access_token);
    // A real Keycloak ID token is refused with migration guidance, selected explicitly or not.
    await refused(neo4j.auth.bearer(tokens.id_token), /ID-token credential mode is unsupported/);
    await refused(neo4j.auth.custom('', tokens.id_token, 'oidc-fixture', 'bearer'), /ID-token credential mode is unsupported/);
    // A separate context: the reader's IdP session cookie must not sign the administrator in.
    const adminContext = await browser.newContext();
    const administrator = await controlledPkce(await adminContext.newPage(), 'external_admin');
    await adminContext.close();
    await tokenCheck(administrator.tokens.access_token, ['/db-admin']);
    await bearerAdministration(administrator.tokens.access_token);
    // This controlled OAuth client is independent of the packaged Browser lane (scripts/oidc-browser-check.py).
    await context.close();
  } finally { await browser.close(); }
}
try {
  await check('TLS verified discovery and endpoint identity', async () => {
    const response = await request(`${issuer}/.well-known/openid-configuration`);
    assert.equal(response.status, 200);
    const discovery = response.json();
    assert.equal(discovery.issuer, issuer);
    for (const key of ['authorization_endpoint', 'token_endpoint', 'jwks_uri']) assert(discovery[key].startsWith(issuer + '/'));
    await assert.rejects(() => request(`${issuer}/.well-known/openid-configuration`, { trusted: false }),
      error => ['UNABLE_TO_VERIFY_LEAF_SIGNATURE', 'SELF_SIGNED_CERT_IN_CHAIN', 'UNABLE_TO_GET_ISSUER_CERT_LOCALLY'].includes(error.code));
    await assert.rejects(() => request(`https://keycloak:${cfg.idpPort}/realms/dozer-fixture/.well-known/openid-configuration`),
      error => error.code === 'ERR_TLS_CERT_ALTNAME_INVALID');
    const health = await request(`https://${cfg.idpHost}:9000/health/ready`);
    assert.equal(health.status, 200);
    assert.equal(health.json().status, 'UP');
  });
  await check('realm clients identities and service group readback', realmCheck);
  await check('signed resource access token from independent service client', async () => {
    const tokens = await issue('dozer-service', cfg.secrets.service);
    await tokenCheck(tokens.access_token, ['/db-service']);
    assert.equal(tokens.id_token, undefined);
  });
  await check('password grant forbidden for public Browser client', async () => {
    const response = await request(`${issuer}/protocol/openid-connect/token`, { method: 'POST', form: {
      grant_type: 'password', client_id: 'dozer-browser', username: 'external_reader', password: cfg.userPasswords.external_reader
    } });
    assert.equal(response.status, 400);
    assert.equal(response.json().error, 'unauthorized_client');
  });
  await check('PKCE and exact redirect enforcement', async () => {
    for (const redirect of [cfg.redirect, cfg.dbOrigin + '/wrong-callback']) {
      const url = new URL(`${issuer}/protocol/openid-connect/auth`);
      url.search = new URLSearchParams({ client_id: 'dozer-browser', redirect_uri: redirect, response_type: 'code', scope: 'openid' });
      const response = await request(url);
      if (redirect === cfg.redirect) {
        assert.equal(response.status, 302);
        const refusal = new URL(response.headers.location);
        assert.equal(refusal.origin, cfg.dbOrigin);
        assert.equal(refusal.searchParams.get('error'), 'invalid_request');
        assert.equal(refusal.searchParams.get('code'), null);
      } else assert.equal(response.status, 400);
    }
  });
  if (process.argv.includes('--seed')) await check('native identity setup', nativeSeed);
  await check('authenticated native reader writer and administrator policy', nativeCheck);
  await check('independent service bearer admission and database denied controls', async () => {
    const tokens = await issue('dozer-service', cfg.secrets.service);
    await bearerPolicy(tokens.access_token);
    await explicitDispatch(tokens.access_token);
    const operator = await issue('fixture-operator', cfg.secrets.operator);
    await refused(neo4j.auth.bearer(operator.access_token));
    await refused(neo4j.auth.custom('', operator.access_token, 'oidc-fixture', 'bearer'));
  });
  await check('trusted packaged Browser and real PKCE access token issuance', browserCheck);
  Object.assign(evidence, {
    boundary: 'Native and independent Keycloak access-token Bolt authorization; controlled PKCE client is not packaged Browser SSO; no immediate revocation claim',
    versions: { node: process.version, playwright: '1.58.2', fixtureJavascriptDriver: javascriptDriverVersion,
      packagedBrowserJavascriptDriver: '5.26.0 (separate Browser lane; unchanged)',
      independentJavaDriver: 'pinned and recorded by scripts/oidc-java-check.py (separate core harness and dedicated Keycloak probe; not executed by this JS runner)',
      independentJavaJdk: 'Temurin 21.0.13.1+2 (core harness; not executed by this runner)',
      chromium: chromiumVersion,
      toolHashes: Object.fromEntries(['/usr/bin/openssl', '/usr/bin/curl', '/usr/bin/certutil'].map(path =>
        [path, crypto.createHash('sha256').update(fs.readFileSync(path)).digest('hex')])),
      curl: execFileSync('curl', ['--version'], { encoding: 'utf8' }).split('\n')[0],
      openssl: execFileSync('openssl', ['version'], { encoding: 'utf8' }).trim(),
      nss: execFileSync('dpkg-query', ['-W', '-f=${Version}', 'libnss3'], { encoding: 'utf8' }) }
  });
  persist('PASS');
  console.log('RESULT PASS');
} catch (error) {
  // Never print provider responses, URLs, exception messages, tokens, codes, passwords or Browser artifacts.
  const location = error.stack?.match(/file:\/\/\/runner\/probe.mjs:(\d+)/)?.[1] || 'unknown';
  const type = /^[A-Za-z.]+$/.test(error.code || '') ? error.code : 'ProbeFailure';
  persist('FAIL', { type, line: location });
  console.error(`RESULT FAIL (${scenario}; line ${location}; ${type})`);
  process.exitCode = 1;
}
