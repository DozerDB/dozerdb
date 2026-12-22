/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
// Drives a running DozerDB Browser through its screens in headless Chromium and records every request, beacon and
// socket. Any host but the server's own fails. scripts/outgoing-traffic-check.py starts the server and runs this.
//
// Usage: node scripts/outgoing-traffic.mjs <http-origin> <password>
//
// Chromium takes every outside address to a recorder on this machine, so nothing leaves it, and what a worker opens is
// seen as well as what the page does.
import assert from 'node:assert/strict';
import net from 'node:net';
import { chromium } from 'playwright';
import { waitLimitSeconds } from './wait_limit.mjs';

const TIMEOUT = waitLimitSeconds() * 1000;
// Time for a report that a page sends on a timer after its last action.
const SETTLE = 8000;
const CONTROL = 'outgoing-control.example';
const [origin, password] = process.argv.slice(2);
if (!origin || !password) {
  console.error('Usage: node scripts/outgoing-traffic.mjs <http-origin> <password>');
  process.exit(2);
}
const own = new URL(origin).hostname;

/** The name in a TLS greeting: its server_name extension (type 0) holds a list with one entry of type 0. */
function greeted(data) {
  for (let at = 0; at + 9 < data.length; at++) {
    const length = data.readUInt16BE(at + 7);
    if (data.readUInt16BE(at) === 0 && data[at + 6] === 0 && length > 0 && data.readUInt16BE(at + 2) === length + 5
      && data.readUInt16BE(at + 4) === length + 3) return data.toString('latin1', at + 9, at + 9 + length);
  }
  return undefined;
}

/** Takes the connections meant for outside hosts and notes which host each asks for: the name in a TLS greeting or in
 * an HTTP Host header. */
const arrived = new Set();
const recorder = net.createServer(socket => {
  socket.on('error', () => undefined);
  socket.once('data', data => {
    const host = /^Host: *([^\r:]+)/im.exec(data.toString('latin1'))?.[1] ?? greeted(data);
    arrived.add(host?.toLowerCase() ?? 'a host without a name');
    socket.destroy();
  });
});

/** A context that records the outside addresses its pages ask for. */
async function watched(browser) {
  const context = await browser.newContext();
  context.setDefaultTimeout(TIMEOUT);
  const outside = new Set();
  // A reporter that samples sends for a share of the sessions only, chosen with a random number below its rate. Small
  // numbers, still all different, choose every session.
  await context.addInitScript(() => {
    let calls = 0;
    Math.random = () => (++calls % 1e6) / 1e9;
  });
  const note = (kind, address) => {
    const url = new URL(address);
    if (/^(https?|wss?):$/.test(url.protocol) && url.hostname !== own) outside.add(`${kind} ${url.host}${url.pathname}`);
  };
  context.on('request', request => note(request.method(), request.url()));
  const page = await context.newPage();
  // Playwright reports a socket only once it is connected; the browser itself reports its creation.
  const network = await context.newCDPSession(page);
  await network.send('Network.enable');
  network.on('Network.webSocketCreated', socket => note('WebSocket', socket.url));
  return { context, page, outside };
}

/** Runs a statement or command and waits for its frame. */
async function run(page, statement) {
  await page.evaluate(() => document.querySelectorAll('[data-testid="frame"]')
    .forEach(frame => frame.setAttribute('data-seen', '1')));
  await page.getByTestId('activeEditor').click();
  const editor = page.locator('[id^=monaco-] textarea').first();
  await editor.press('ControlOrMeta+A');
  await editor.press('Backspace');
  await editor.pressSequentially(statement);
  await page.getByTestId('editor-Run').click();
  await page.locator('[data-testid="frame"]:not([data-seen])').first().waitFor();
}

async function signIn(page) {
  await page.goto(`${origin}/browser/`);
  const method = page.getByTestId('authenticationMethod');
  await page.getByTestId('username').waitFor();
  if (await method.count()) await method.selectOption('NATIVE');
  await page.getByTestId('username').fill('neo4j');
  await page.getByTestId('password').fill(password);
  await page.getByTestId('connect').click();
  await page.getByText('You are connected as user').first().waitFor();
}

const SCENARIOS = {
  'control: an outside request, beacon and socket are recorded': async ({ page, outside }) => {
    // Not a Browser page: its content security policy could refuse them first.
    await page.goto('about:blank');
    await page.evaluate(host => {
      fetch(`https://${host}/request`).catch(() => undefined);
      navigator.sendBeacon(`https://${host}/beacon`, 'x');
      new WebSocket(`wss://${host}/socket`);
      const script = `new WebSocket('wss://worker.${host}/socket')`;
      window.controlWorker = new Worker(URL.createObjectURL(new Blob([script])));
    }, CONTROL);
    const expected = ['GET', 'POST', 'WebSocket'];
    const end = Date.now() + TIMEOUT;
    const kinds = () => [...outside].filter(entry => entry.includes(CONTROL)).map(entry => entry.split(' ')[0]).sort();
    const hosts = [CONTROL, `worker.${CONTROL}`];
    const complete = () => kinds().length >= expected.length && hosts.every(host => arrived.has(host));
    while (!complete() && Date.now() < end) await page.waitForTimeout(100);
    assert.deepEqual(kinds(), expected);
    for (const host of hosts) assert(arrived.delete(host), `the recorder did not see ${host}`);
    outside.clear();
  },
  'the connect form': async ({ page }) => {
    await page.goto(`${origin}/browser/`);
    await page.getByTestId('username').waitFor();
    await page.waitForTimeout(SETTLE);
  },
  'signing in, queries, commands, every drawer, an error and leaving': async ({ page }) => {
    await signIn(page);
    for (const statement of ['RETURN 1 AS one', 'RETRN 1', ':sysinfo', ':help', ':play start', ':server status']) {
      await run(page, statement);
    }
    const drawers = page.locator('[data-testid^="navigation"]:visible');
    const count = await drawers.count();
    assert(count >= 4, `only ${count} drawers found`);
    for (let index = 0; index < count; index++) {
      await drawers.nth(index).click();
      await page.waitForTimeout(500);
    }
    // What a crash reporter would pick up.
    await page.evaluate(() => {
      setTimeout(() => { throw new Error('outgoing-traffic-check'); });
      Promise.reject(new Error('outgoing-traffic-check'));
    });
    await page.waitForTimeout(SETTLE);
    // What a reporter keeps for the moment the page is left.
    await page.goto('about:blank');
    await page.waitForTimeout(1000);
  }
};

await new Promise(resolve => recorder.listen(0, '127.0.0.1', resolve));
const browser = await chromium.launch({
  args: [`--host-resolver-rules=MAP * 127.0.0.1:${recorder.address().port} , EXCLUDE ${own}`]
});
try {
  await Promise.all(Object.entries(SCENARIOS).map(async ([name, scenario]) => {
    let session;
    try {
      session = await watched(browser);
      await scenario(session);
      assert.deepEqual([...session.outside].sort(), [], 'contacted outside hosts');
      console.log(`PASS browser: ${name}`);
    } catch (error) {
      process.exitCode = 1;
      console.log(`FAIL browser: ${name}: ${error.message}`);
    } finally {
      await session?.context.close();
    }
  }));
  if (arrived.size) {
    process.exitCode = 1;
    console.log(`FAIL browser: connections to outside hosts: ${[...arrived].sort().join(', ')}`);
  }
} finally {
  await browser.close();
  recorder.close();
}
