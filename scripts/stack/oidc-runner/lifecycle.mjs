/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
// Token lifecycle against the packaged database and the fixture's Keycloak: group removal, account disable and
// logout, each for new token issuance, the already issued token, a reused connection, an open transaction and a
// running statement; then expiry and same-identity driver renewal; identity-change attempts through a token
// manager and per-session credentials; a renewal that must not extend an admitted transaction's deadline; and an
// explicit transaction that must not be replayed after renewal. Prints scenario names, codes and measured
// seconds only; never a token, password, code, URL or provider response.
import assert from 'node:assert/strict';
import fs from 'node:fs';
import https from 'node:https';
import crypto from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { chromium } from 'playwright';
import neo4j from 'neo4j-driver';
import { requestLimitSeconds } from './wait_limit.mjs';

const cfg = JSON.parse(fs.readFileSync('/state/private.json'));
const ca = fs.readFileSync('/state/tls/root.crt');
const issuer = `${cfg.idpOrigin}/realms/dozer-fixture`;
const admin = `${cfg.idpOrigin}/admin/realms/dozer-fixture`;
const bolt = `bolt://${cfg.dbHost}:${cfg.boltPort}`;
const TOKEN_EXPIRED = 'Neo.ClientError.Security.TokenExpired';
// One request, connection or driver connect takes the request limit of the run (half its wait limit).
const REQUEST = requestLimitSeconds() * 1000;
const driverConfig = {
  encrypted: 'ENCRYPTION_ON', trust: 'TRUST_CUSTOM_CA_SIGNED_CERTIFICATES',
  trustedCertificates: ['/state/tls/root.crt'], connectionTimeout: REQUEST, connectionAcquisitionTimeout: REQUEST + 5000
};
const javascriptDriverVersion = JSON.parse(fs.readFileSync('/runner/node_modules/neo4j-driver/package.json')).version;
assert.equal(javascriptDriverVersion, '6.3.0');
let scenario = 'initialization';
// Fixed names and counts only; reported with a failure.
let detail = '';
// Driver and Playwright errors can carry URLs, tokens or provider responses: report only the scenario.
process.on('unhandledRejection', () => {
  console.error(`RESULT FAIL (${scenario}; unhandled rejection)`);
  process.exit(1);
});
const opened = [];

function pass(name) { console.log(`PASS ${name}`); }
// Measured values are numbers and fixed names only.
function measure(name, seconds) { console.log(`MEASURE ${name} ${seconds.toFixed(1)}`); }
function request(url, { method = 'GET', form, json, token } = {}) {
  return new Promise((resolve, reject) => {
    const data = form ? new URLSearchParams(form).toString() : json ? JSON.stringify(json) : undefined;
    const req = https.request(url, { method, ca, timeout: REQUEST,
      headers: { ...(form ? { 'Content-Type': 'application/x-www-form-urlencoded' } : {}),
        ...(json ? { 'Content-Type': 'application/json' } : {}),
        ...(token ? { Authorization: `Bearer ${token}` } : {}) } }, res => {
      let body = '';
      res.on('data', chunk => { body += chunk; if (body.length > 1048576) req.destroy(new Error('bounded response')); });
      res.on('end', () => resolve({ status: res.statusCode, body, json: () => JSON.parse(body) }));
    });
    req.on('error', reject);
    req.on('timeout', () => req.destroy(new Error('request timeout')));
    req.end(data);
  });
}
const claims = token => JSON.parse(Buffer.from(token.split('.')[1], 'base64url'));
async function clientCredentials(client, secret) {
  const response = await request(`${issuer}/protocol/openid-connect/token`, {
    method: 'POST', form: { grant_type: 'client_credentials', client_id: client, client_secret: secret } });
  assert.equal(response.status, 200, 'client credentials issuance');
  return response.json();
}
async function refresh(refreshToken) {
  return request(`${issuer}/protocol/openid-connect/token`, { method: 'POST',
    form: { grant_type: 'refresh_token', client_id: 'dozer-browser', refresh_token: refreshToken } });
}
// An independent public OAuth client: a real Authorization Code + S256 PKCE exchange.
async function pkce(browser, user) {
  const context = await browser.newContext();
  try {
    const page = await context.newPage();
    const verifier = crypto.randomBytes(48).toString('base64url');
    const state = crypto.randomBytes(24).toString('base64url');
    const auth = new URL(`${issuer}/protocol/openid-connect/auth`);
    auth.search = new URLSearchParams({ client_id: 'dozer-browser', redirect_uri: cfg.redirect,
      response_type: 'code', scope: 'openid', state, nonce: crypto.randomBytes(24).toString('base64url'),
      code_challenge: crypto.createHash('sha256').update(verifier).digest('base64url'), code_challenge_method: 'S256' });
    await page.goto(auth.href);
    await page.locator('#username').fill(user);
    await page.locator('#password').fill(cfg.userPasswords[user]);
    const [arrival] = await Promise.all([
      page.waitForRequest(r => r.isNavigationRequest() && r.url().startsWith(cfg.redirect + '&')),
      page.locator('#kc-login').click()
    ]);
    const callback = new URL(arrival.url());
    assert.equal(callback.searchParams.get('state'), state);
    const exchange = await request(`${issuer}/protocol/openid-connect/token`, { method: 'POST', form: {
      grant_type: 'authorization_code', client_id: 'dozer-browser', redirect_uri: cfg.redirect,
      code: callback.searchParams.get('code'), code_verifier: verifier } });
    assert.equal(exchange.status, 200, 'authorization code exchange');
    return exchange.json();
  } finally { await context.close(); }
}
// Static credentials never retry; the renewing driver keeps the driver's default retry so that it can renew.
function driver(auth, retry = false) {
  const created = neo4j.driver(bolt, auth, retry ? driverConfig : { ...driverConfig, maxTransactionRetryTime: 0 });
  opened.push(created);
  return created;
}
const READ = 'MATCH (n:FixtureProbe) RETURN n.value AS value';
// A native administrator over its own driver: an independent view of the server's open transactions.
async function nativeRun(database, cypher, params = {}) {
  const administrator = driver(neo4j.auth.basic('neo4j', cfg.native.admin));
  const session = administrator.session({ database });
  try { return await session.run(cypher, params); } finally { await session.close(); }
}
async function read(runner) {
  const result = await runner.run(READ);
  return result.records.map(r => r.get('value').toNumber());
}
async function refusedCode(operation) {
  try { await operation(); } catch (error) { return error.code || 'unknown'; }
  return 'admitted';
}
async function main() {
  scenario = 'realm administration';
  // The operator's own token expires like any other: take a fresh one for each administrative request.
  const adminRequest = async (path, options = {}) => {
    const operator = (await clientCredentials('fixture-operator', cfg.secrets.operator)).access_token;
    const response = await request(admin + path, { ...options, token: operator });
    assert(response.status >= 200 && response.status < 300, 'realm administration');
    return response.body ? response.json() : null;
  };
  const [reader] = (await adminRequest('/groups?search=db-reader&exact=true')).filter(g => g.path === '/db-reader');
  const users = {};
  const restore = async () => {
    await adminRequest(`/users/${users.lifecycle_group.id}/groups/${reader.id}`, { method: 'PUT' });
    await adminRequest(`/users/${users.lifecycle_disabled.id}`, { method: 'PUT', json: { enabled: true } });
  };
  for (const name of ['lifecycle_group', 'lifecycle_disabled', 'lifecycle_logout']) {
    const [user] = await adminRequest(`/users?username=${name}&exact=true`);
    users[name] = { id: user.id, group: reader.id };
  }
  // Idempotent: an earlier interrupted run may have left a change behind.
  await restore();
  for (const [name, user] of Object.entries(users)) {
    assert.equal((await adminRequest(`/users/${user.id}`)).enabled, true, name);
    assert.deepEqual((await adminRequest(`/users/${user.id}/groups`)).map(g => g.path), ['/db-reader'], name);
  }
  pass('lifecycle identities enabled with the reader group');

  const home = '/tmp/lifecycle-browser-home';
  for (const path of ['.pki/nssdb', '.local/share/pki/nssdb']) {
    fs.mkdirSync(`${home}/${path}`, { recursive: true });
    execFileSync('certutil', ['-N', '-d', `sql:${home}/${path}`, '--empty-password']);
    execFileSync('certutil', ['-A', '-d', `sql:${home}/${path}`, '-n', 'dozer-fixture', '-t', 'C,,', '-i', '/state/tls/root.crt']);
  }
  const browser = await chromium.launch({ env: { ...process.env, HOME: home }, args: ['--no-sandbox'] });
  const sessions = {};
  // Another user's interactive token, for the identity-change attempts below; never revoked here.
  let other;
  try {
    scenario = 'interactive issuance';
    for (const name of Object.keys(users)) sessions[name] = await pkce(browser, name);
    other = await pkce(browser, 'external_reader');
  } finally { await browser.close(); }
  pass('three interactive PKCE sign-ins issue access and refresh tokens');

  scenario = 'admitted work before revocation';
  const state = {};
  for (const [name, tokens] of Object.entries(sessions)) {
    const access = tokens.access_token;
    const expiry = claims(access).exp;
    const connection = driver(neo4j.auth.bearer(access));
    const open = connection.session({ database: 'neo4j' });
    const transaction = open.beginTransaction();
    assert.deepEqual(await read(transaction), [41]);
    state[name] = { access, expiry, connection, open, transaction };
  }
  // One statement that is still computing when the token expires.
  const computing = state.lifecycle_group.connection.session({ database: 'neo4j' });
  const running = computing.run('UNWIND range(1, 40000000000) AS x WITH x WHERE x < 0 RETURN count(x) AS n')
    .then(() => 'completed', error => error.code || 'unknown');
  // While those hold their connections, one more authenticated connection returns to each pool idle, to be
  // reused after the revocation.
  for (const entry of Object.values(state)) {
    const warm = entry.connection.session({ database: 'neo4j' });
    try { assert.deepEqual(await read(warm), [41]); } finally { await warm.close(); }
  }
  pass('reader tokens admitted with an open transaction each and a running statement');

  scenario = 'identity provider revocation';
  const revokedAt = Date.now() / 1000;
  await adminRequest(`/users/${users.lifecycle_group.id}/groups/${users.lifecycle_group.group}`, { method: 'DELETE' });
  await adminRequest(`/users/${users.lifecycle_disabled.id}`, { method: 'PUT', json: { enabled: false } });
  await adminRequest(`/users/${users.lifecycle_logout.id}/logout`, { method: 'POST' });
  pass('group removed, account disabled and sessions logged out at the identity provider');

  try {
    scenario = 'new token issuance after revocation';
    const regrouped = await refresh(sessions.lifecycle_group.refresh_token);
    assert.equal(regrouped.status, 200, 'group removal does not end the IdP session');
    const reissued = regrouped.json().access_token;
    assert(!(claims(reissued).groups || []).includes('/db-reader'), 'a reissued token keeps the removed group');
    const reissuedOutcome = await refusedCode(async () => {
      const session = driver(neo4j.auth.bearer(reissued)).session({ database: 'neo4j' });
      try { return await read(session); } finally { await session.close(); }
    });
    // Without its group the identity holds no database authority: refused, or admitted with nothing visible.
    assert(reissuedOutcome === 'Neo.ClientError.Security.Unauthorized' || reissuedOutcome === 'admitted');
    if (reissuedOutcome === 'admitted') {
      const session = driver(neo4j.auth.bearer(reissued)).session({ database: 'neo4j' });
      try { assert.deepEqual(await read(session), []); } finally { await session.close(); }
    }
    console.log(`OBSERVED reissued-without-group ${reissuedOutcome === 'admitted' ? 'admitted-no-data' : 'unauthorized'}`);
    for (const name of ['lifecycle_disabled', 'lifecycle_logout']) {
      const refused = await refresh(sessions[name].refresh_token);
      assert.equal(refused.status, 400, `${name} refresh`);
      assert.equal(refused.json().error, 'invalid_grant');
    }
    pass('issuance: reissued token lacks the group; disabled and logged-out refresh refused');

    scenario = 'issued tokens before expiry';
    for (const [name, entry] of Object.entries(state)) {
      assert(Date.now() / 1000 < entry.expiry - 5, 'checks must run before expiry');
      const fresh = driver(neo4j.auth.bearer(entry.access)).session({ database: 'neo4j' });
      try { assert.deepEqual(await read(fresh), [41], `${name} existing token`); } finally { await fresh.close(); }
      const reused = entry.connection.session({ database: 'neo4j' });
      try { assert.deepEqual(await read(reused), [41], `${name} reused connection`); } finally { await reused.close(); }
      assert.deepEqual(await read(entry.transaction), [41], `${name} open transaction`);
    }
    pass('until expiry the issued token still authenticates new, reused and transactional work (no offline revocation)');

    scenario = 'renewal setup';
    // Each renewing driver counts the tokens its manager asks for. withExpiry also tells the manager when the
    // token expires, so that it renews before the server would refuse it.
    const renewal = withExpiry => {
      const counter = { issued: 0, firstExpiry: undefined };
      counter.driver = driver(neo4j.authTokenManagers.bearer({ tokenProvider: async () => {
        counter.issued += 1;
        const token = (await clientCredentials('dozer-service', cfg.secrets.service)).access_token;
        if (counter.issued === 1) counter.firstExpiry = claims(token).exp;
        return { token: neo4j.auth.bearer(token),
          ...(withExpiry ? { expiration: new Date(claims(token).exp * 1000) } : {}) };
      } }), true);
      return counter;
    };
    const identity = async counter => (await counter.driver.executeQuery('SHOW CURRENT USER YIELD user', {},
      { database: 'system' })).records[0].get('user');
    const denied = renewal(false);
    await identity(denied);
    const denial = await refusedCode(() => denied.driver.executeQuery('MATCH (n:FixtureProbe) SET n.value = 999', {},
      { database: 'neo4j' }));
    assert.equal(denial, 'Neo.ClientError.Security.Forbidden');
    assert.equal(denied.issued, 1, 'a denial must not renew the token');
    // Renewal on the server's report: the pooled connection stays authenticated with the first token.
    const reactive = renewal(false);
    const before = await identity(reactive);
    const proactive = renewal(true);
    assert.equal(await identity(proactive), before, 'one service identity');
    assert.equal(reactive.issued, 1);
    assert.equal(proactive.issued, 1);
    // An explicit transaction of the reactive driver, open across expiry: it must not be replayed after renewal.
    const explicitSession = reactive.driver.session({ database: 'neo4j' });
    const explicit = await explicitSession.beginTransaction();
    assert.deepEqual(await read(explicit), [41]);
    pass('renewing drivers admitted; a denial is not renewed');

    scenario = 'identity change through the token manager';
    // The manager first returns the service token and says it expires in three seconds; when asked again it
    // returns another user's token. Pooled connections then re-authenticate as that user for new work only.
    const openOf = async username => (await nativeRun('system',
      "SHOW TRANSACTIONS YIELD username, database WHERE username = $username AND database = 'neo4j' RETURN count(*) AS n",
      { username })).records[0].get('n').toNumber();
    const otherUser = await (async () => {
      const session = driver(neo4j.auth.bearer(other.access_token)).session({ database: 'system' });
      try { return (await session.run('SHOW CURRENT USER YIELD user')).records[0].get('user'); } finally { await session.close(); }
    })();
    assert.notEqual(otherUser, before, 'two distinct identities');
    const switching = { issued: 0 };
    switching.driver = driver(neo4j.authTokenManagers.bearer({ tokenProvider: async () => {
      switching.issued += 1;
      if (switching.issued === 1) {
        const token = (await clientCredentials('dozer-service', cfg.secrets.service)).access_token;
        // Not a wait limit: the expiry hint that makes the driver ask its manager again three seconds from now.
        return { token: neo4j.auth.bearer(token), expiration: new Date(Date.now() + 3000) };
      }
      return { token: neo4j.auth.bearer(other.access_token), expiration: new Date(claims(other.access_token).exp * 1000) };
    } }), true);
    assert.equal(await identity(switching), before);
    const heldSession = switching.driver.session({ database: 'neo4j' });
    const held = await heldSession.beginTransaction();
    assert.deepEqual(await read(held), [41]);
    const serviceOpen = await openOf(before);
    await new Promise(resolve => setTimeout(resolve, 3500));
    assert.equal(await identity(switching), otherUser, 'new work runs as the identity the manager now returns');
    assert.equal(switching.issued, 2);
    // The open transaction is still the service identity's, and it keeps working as that identity.
    assert.equal(await openOf(before), serviceOpen, 'the open transaction kept its identity');
    assert.deepEqual(await read(held), [41]);
    await held.commit();
    await heldSession.close();
    // A session that asks for another user's credential runs as that user; the next default session does not.
    const asOther = switching.driver.session({ database: 'system', auth: neo4j.auth.bearer(other.access_token) });
    try { assert.equal((await asOther.run('SHOW CURRENT USER YIELD user')).records[0].get('user'), otherUser); }
    finally { await asOther.close(); }
    const borrowed = proactive.driver.session({ database: 'system', auth: neo4j.auth.bearer(other.access_token) });
    try { assert.equal((await borrowed.run('SHOW CURRENT USER YIELD user')).records[0].get('user'), otherUser); }
    finally { await borrowed.close(); }
    assert.equal(await identity(proactive), before, 'a pooled connection used for another user is not reused as it');
    pass('identity change: new work follows the credential presented, an open transaction keeps the identity it was admitted with');

    scenario = 'renewal does not extend a deadline';
    // A transaction admitted with one token keeps that token's deadline when the driver renews ahead of expiry.
    const extending = { issued: 0 };
    extending.driver = driver(neo4j.authTokenManagers.bearer({ tokenProvider: async () => {
      extending.issued += 1;
      const token = (await clientCredentials('dozer-service', cfg.secrets.service)).access_token;
      if (extending.issued === 1) extending.firstExpiry = claims(token).exp;
      // The first token is declared to expire after 35 s, so that the renewal comes long before its real expiry.
      // Not a wait limit: that declared expiry, a value of the scenario.
      return { token: neo4j.auth.bearer(token),
        expiration: new Date(extending.issued === 1 ? Date.now() + 35000 : claims(token).exp * 1000) };
    } }), true);
    assert.equal(await identity(extending), before);
    const deadlineSession = extending.driver.session({ database: 'neo4j' });
    const admitted = await deadlineSession.beginTransaction();
    assert.deepEqual(await read(admitted), [41]);
    // Not a wait limit: the instant just after the declared expiry, waited out in full below.
    const renewAfter = Date.now() + 36000;
    const firstExpiry = Math.max(reactive.firstExpiry, proactive.firstExpiry, extending.firstExpiry);
    pass('a transaction admitted with a token that the driver will renew ahead of expiry');

    scenario = 'expiry';
    const last = Math.max(firstExpiry, ...Object.values(state).map(entry => entry.expiry));
    while (Date.now() < renewAfter) await new Promise(resolve => setTimeout(resolve, 250));
    // Ahead of the first token's expiry, new work makes the driver renew; the open transaction keeps the old token.
    assert.equal(await identity(extending), before);
    assert.equal(extending.issued, 2, 'renewed ahead of expiry');
    assert.deepEqual(await read(admitted), [41]);
    while (Date.now() / 1000 < last + 3) await new Promise(resolve => setTimeout(resolve, 250));
    const statement = await running;
    const statementEnded = Date.now() / 1000;
    assert.equal(statement, TOKEN_EXPIRED, 'running statement');
    measure('running-statement-ended-after-expiry', statementEnded - state.lifecycle_group.expiry);
    await computing.close().catch(() => {});
    for (const [name, entry] of Object.entries(state)) {
      assert.equal(await refusedCode(() => entry.transaction.run(READ)), TOKEN_EXPIRED, `${name} open transaction`);
      await entry.open.close().catch(() => {});
      const reused = entry.connection.session({ database: 'neo4j' });
      try { assert.equal(await refusedCode(() => reused.run(READ)), TOKEN_EXPIRED, `${name} reused connection`); }
      finally { await reused.close().catch(() => {}); }
      const fresh = driver(neo4j.auth.bearer(entry.access)).session({ database: 'neo4j' });
      try { assert.equal(await refusedCode(() => fresh.run(READ)), TOKEN_EXPIRED, `${name} new connection`); }
      finally { await fresh.close().catch(() => {}); }
      measure(`${name}-revocation-to-expiry`, entry.expiry - revokedAt);
    }
    pass('at expiry the running statement, open transactions, reused and new connections end as token expired');

    scenario = 'deadline after renewal';
    // The renewed connection works on; the transaction admitted with the first token ended at that token's expiry.
    assert(Date.now() / 1000 > extending.firstExpiry, 'checked after the first token expired');
    assert.equal(await refusedCode(() => read(admitted)), TOKEN_EXPIRED, 'the admitted transaction');
    await deadlineSession.close().catch(() => {});
    assert.equal(await identity(extending), before, 'renewed work continues');
    assert.equal(extending.issued, 2, 'no further renewal');
    // An expired credential presented for one session is refused for that session only.
    const expiredSession = extending.driver.session({ database: 'system', auth: neo4j.auth.bearer(sessions.lifecycle_logout.access_token) });
    try {
      const refused = await refusedCode(() => expiredSession.run('SHOW CURRENT USER YIELD user'));
      assert.notEqual(refused, 'admitted', 'an expired session credential was admitted');
      // The JavaScript driver 6.3.0 reports a refused per-session login as its own ProtocolError.
      console.log(`OBSERVED expired-session-credential ${/^[A-Za-z.]+$/.test(refused) ? refused : 'other'}`);
    } finally { await expiredSession.close().catch(() => {}); }
    assert.equal(await identity(extending), before, 'the pool still serves its own identity');
    pass('a renewal never extends an admitted transaction past its token; an expired session credential is refused alone');

    scenario = 'explicit transaction not replayed';
    assert.equal(await refusedCode(() => read(explicit)), TOKEN_EXPIRED, 'the explicit transaction');
    scenario = 'renewal';
    for (const [name, counter] of [['reactive', reactive], ['proactive', proactive]]) {
      let records;
      try {
        records = (await counter.driver.executeQuery(READ, {}, { database: 'neo4j' })).records;
      } catch (failure) {
        detail = `; ${name} issued ${counter.issued}; retryable ${failure.retryable === true}`;
        throw failure;
      }
      assert.deepEqual(records.map(r => r.get('value').toNumber()), [41], name);
      assert.equal(counter.issued, 2, `${name}: expiry renews exactly once`);
      assert.equal(await identity(counter), before, `${name}: renewal keeps the same identity`);
      assert.equal(counter.issued, 2, name);
    }
    pass('bearer managers renew once, on token expired or ahead of expiry, as the same identity');
    // After the renewal the explicit transaction is still over: the driver did not replay it with the new token.
    assert.notEqual(await refusedCode(() => read(explicit)), 'admitted', 'the explicit transaction was replayed');
    await explicitSession.close().catch(() => {});
    pass('an explicit transaction ended by expiry is not replayed after the renewal');
  } catch (failure) {
    // Restore without hiding the failure that ended the lane.
    await restore().catch(() => {});
    throw failure;
  } finally {
    for (const created of opened) await created.close().catch(() => {});
  }
  scenario = 'restore realm';
  await restore();
  pass('realm restored');
  console.log(`VERSION javascript-driver ${javascriptDriverVersion}`);
}
try {
  await main();
  console.log('RESULT PASS');
} catch (error) {
  for (const created of opened) await created.close().catch(() => {});
  // Never print provider responses, URLs, exception messages, tokens, codes or passwords.
  const location = error.stack?.match(/file:\/\/\/runner\/lifecycle.mjs:(\d+)/)?.[1] || 'unknown';
  const type = /^[A-Za-z.]+$/.test(error.code || '') ? error.code : 'ProbeFailure';
  console.error(`RESULT FAIL (${scenario}; line ${location}; ${type}${detail})`);
  process.exitCode = 1;
}
