/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
// Signs in to a running single sign-on demo (docker/keycloak-sso/docker-compose.yml) as its guide describes, in
// headless Chromium. scripts/sso-quickstart-check.py starts the demo and runs this script.
//
// Usage: node scripts/sso-quickstart.mjs <http-origin> <keycloak-origin>
//
// The Browser page is plain HTTP on localhost and Keycloak's certificate is the demo's own. Chromium first has to
// refuse that certificate; after that the contexts accept it, as a user does on the browser's warning page.
import assert from 'node:assert/strict';
import { chromium } from 'playwright';
import { waitLimitSeconds } from './wait_limit.mjs';

const TIMEOUT = waitLimitSeconds() * 1000;
const PASSWORD = 'demo-password';
const FORBIDDEN = /Neo\.ClientError\.Security\.Forbidden/;
const [origin, keycloak] = process.argv.slice(2);
if (!origin || !keycloak) {
  console.error('Usage: node scripts/sso-quickstart.mjs <http-origin> <keycloak-origin>');
  process.exit(2);
}

/** A Browser context of its own, whose every wait takes the shared limit. */
async function newContext(browser, options) {
  const context = await browser.newContext(options);
  context.setDefaultTimeout(TIMEOUT);
  return context;
}

/** Opens the Browser and clicks the connect form's Keycloak button. */
async function chooseKeycloak(page) {
  await page.goto(`${origin}/browser/`);
  await page.getByTestId('authenticationMethod').selectOption('SSO');
  await page.getByRole('button', { name: 'Keycloak' }).click();
}

/** The Browser's "You are connected as user" frame names the user. A refusal on the connect form ends the wait. */
async function connected(page, user) {
  const frame = page.getByTestId('frame').filter({ hasText: /You are connected as user|\bERROR\b/ }).first();
  await frame.waitFor();
  const shown = (await frame.innerText()).replace(/\s+/g, ' ');
  assert(new RegExp(`You are connected as user ${user}\\b`).test(shown), `not connected as ${user}: ${shown.slice(-200)}`);
}

/** Types a statement into the editor and returns its frame's text once that matches pattern. */
async function run(page, statement, pattern) {
  await page.evaluate(() => document.querySelectorAll('[data-testid="frame"]')
    .forEach(frame => frame.setAttribute('data-seen', '1')));
  await page.getByTestId('activeEditor').click();
  const editor = page.locator('[id^=monaco-] textarea').first();
  await editor.press('ControlOrMeta+A');
  await editor.press('Backspace');
  await editor.pressSequentially(statement);
  await page.getByTestId('editor-Run').click();
  const frame = page.locator('[data-testid="frame"]:not([data-seen])').first();
  await frame.waitFor();
  const deadline = Date.now() + TIMEOUT;
  let text = '';
  while (Date.now() < deadline) {
    text = await frame.evaluate(element => ['frameContents', 'frameStatusbar']
      .flatMap(id => Array.from(element.querySelectorAll(`[data-testid="${id}"]`), part => part.innerText))
      .join(' ').replace(/\s+/g, ' '));
    if (pattern.test(text)) return text;
    if (/Neo\.\w+\.\w+\.\w+/.test(text)) break;
    await page.waitForTimeout(250);
  }
  throw new Error(`${statement}: expected ${pattern}, the frame shows: ${text.slice(0, 300)}`);
}

/** Signs in as user, from the connect form through Keycloak's login page and back. */
async function signIn(page, user) {
  await chooseKeycloak(page);
  await page.locator('#username').fill(user);
  await page.locator('#password').fill(PASSWORD);
  await page.locator('#kc-login').click();
  await connected(page, user);
}

async function signedIn(browser, user, scenario) {
  const context = await newContext(browser, { ignoreHTTPSErrors: true });
  try {
    const page = await context.newPage();
    await signIn(page, user);
    await scenario(page);
  } finally {
    await context.close();
  }
}

const SCENARIOS = {
  'the first click leads to the certificate warning on Keycloak\'s page': async browser => {
    const context = await newContext(browser);
    try {
      const page = await context.newPage();
      const refused = page.waitForEvent('requestfailed', {
        predicate: request => request.url().startsWith(`${keycloak}/`)
      });
      const [request] = await Promise.all([refused, chooseKeycloak(page)]);
      assert.match(request.failure().errorText, /ERR_CERT_AUTHORITY_INVALID/);
      // Only a page can show the warning; a background request would just fail.
      assert.equal(request.isNavigationRequest(), true);
    } finally {
      await context.close();
    }
  },
  'demo-admin signs in, writes and administers': browser => signedIn(browser, 'demo-admin', async page => {
    await run(page, "CREATE (:Demo {name: 'from-admin'})", /Created 1 node|Added 1 label/);
    await run(page, 'SHOW USERS YIELD user RETURN user', /neo4j/);
  }),
  'demo-writer signs in, writes and may not administer': browser => signedIn(browser, 'demo-writer', async page => {
    await run(page, "CREATE (:Demo {name: 'from-writer'})", /Created 1 node|Added 1 label/);
    await run(page, 'CREATE ROLE demo_refused', FORBIDDEN);
  }),
  'demo-architect signs in, adds an index and may not administer': browser => signedIn(browser, 'demo-architect',
    async page => {
      await run(page, 'CREATE INDEX demo_name FOR (n:Demo) ON (n.name)', /Added 1 index/);
      await run(page, 'CREATE ROLE demo_refused', FORBIDDEN);
    }),
  'demo-editor signs in, edits and may not add a label': browser => signedIn(browser, 'demo-editor', async page => {
    await run(page, "MATCH (n:Demo {name: 'from-admin'}) SET n.name = 'from-admin'", /Set 1 property/);
    await run(page, 'CREATE (:DemoRefused)', FORBIDDEN);
  }),
  'demo-reader signs in, reads and may not write': browser => signedIn(browser, 'demo-reader', async page => {
    await run(page, 'MATCH (n:Demo) RETURN n.name AS name ORDER BY name', /from-admin.*from-writer/);
    await run(page, "CREATE (:Demo {name: 'from-reader'})", FORBIDDEN);
    await run(page, 'MATCH (n:Demo) RETURN count(n) AS demo_nodes', /\b2\b/);
  }),
  'signing out on the account page lets another user sign in': browser => signedIn(browser, 'demo-reader', async page => {
    await page.goto(`${keycloak}/realms/dozerdb/account`);
    await page.getByTestId('options-toggle').click();
    await page.getByText('Sign out', { exact: true }).click();
    await page.locator('#username').waitFor();
    await signIn(page, 'demo-writer');
  }),
  'the native administrator still signs in with a password': async browser => {
    const context = await newContext(browser);
    try {
      const page = await context.newPage();
      await page.goto(`${origin}/browser/`);
      await page.getByTestId('authenticationMethod').selectOption('NATIVE');
      await page.getByTestId('username').fill('neo4j');
      await page.getByTestId('password').fill(PASSWORD);
      await page.getByTestId('connect').click();
      await connected(page, 'neo4j');
    } finally {
      await context.close();
    }
  }
};

// Scenarios of one group do not depend on each other and run at the same time; demo-reader reads what the two groups
// before it wrote.
const GROUPS = [
  ['the first click leads to the certificate warning on Keycloak\'s page',
    'the native administrator still signs in with a password', 'demo-admin signs in, writes and administers'],
  ['demo-writer signs in, writes and may not administer',
    'demo-architect signs in, adds an index and may not administer',
    'demo-editor signs in, edits and may not add a label',
    'signing out on the account page lets another user sign in'],
  ['demo-reader signs in, reads and may not write']
];
assert.deepEqual(GROUPS.flat().sort(), Object.keys(SCENARIOS).sort());

const browser = await chromium.launch();
let failed = 0;
try {
  for (const group of GROUPS) {
    await Promise.all(group.map(async name => {
      try {
        await SCENARIOS[name](browser);
        console.log(`PASS ${name}`);
      } catch (error) {
        failed += 1;
        console.log(`FAIL ${name}: ${error.message.split('\n')[0]}`);
      }
    }));
  }
} finally {
  await browser.close();
}
process.exitCode = failed ? 1 : 0;
