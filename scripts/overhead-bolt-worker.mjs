/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
// One Bolt client of the overhead harness (scripts/overhead_harness.py, --api bolt). Its one argument is a JSON
// object: url, user, password, seed, people, operations ([kind, weight, statement] with kind read or write), start,
// warmEnd and end (Unix time in milliseconds) and bucketsPerMs. It opens one connection (one login), waits for start,
// runs the operations drawn from its seeded sequence as auto-commit transactions until end, and prints one JSON line:
// the reads and writes completed in the measured window (warmEnd to end), those started in its second half (late),
// the errors, the first error, and the latency histogram of the completed ones (bucket -> count).
import { createRequire } from 'node:module';
import { performance } from 'node:perf_hooks';
const require = createRequire(new URL('../browser/package.json', import.meta.url));
const neo4j = require('neo4j-driver');

const config = JSON.parse(process.argv[2]);

// mulberry32: a small seeded generator, so that a client's sequence is the same in every round.
function generator(seed) {
  let state = seed >>> 0;
  return () => {
    state = (state + 0x6d2b79f5) >>> 0;
    let t = state;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

const random = generator(config.seed);
const total = config.operations.reduce((sum, [, weight]) => sum + weight, 0);
function pick() {
  let roll = Math.floor(random() * total);
  for (const [kind, weight, statement] of config.operations) {
    if (roll < weight) {
      return [kind, statement, {
        id: neo4j.int(Math.floor(random() * config.people)),
        seq: neo4j.int(Math.floor(random() * 2 ** 30))
      }];
    }
    roll -= weight;
  }
  throw new Error('weights exhausted');
}

// Wall-clock instants on this process's monotonic clock.
const offset = Date.now() - performance.now();
const start = config.start - offset;
const warmEnd = config.warmEnd - offset;
const end = config.end - offset;
const middle = warmEnd + (end - warmEnd) / 2;

const driver = neo4j.driver(config.url, neo4j.auth.basic(config.user, config.password), {
  encrypted: 'ENCRYPTION_OFF',
  maxConnectionPoolSize: 1,
  disableLosslessIntegers: true
});
const counts = { read: 0, write: 0, errors: 0, late: 0 };
const latency = {};
let firstError = null;
try {
  const session = driver.session({ database: 'neo4j' });
  await session.run('RETURN 1'); // the connection and its login, before the window
  const delay = start - performance.now();
  if (delay > 0) await new Promise((resolve) => setTimeout(resolve, delay));
  for (;;) {
    const now = performance.now();
    if (now >= end) break;
    const [kind, statement, parameters] = pick();
    let ok = true;
    try {
      await session.run(statement, parameters);
    } catch (error) {
      ok = false;
      if (firstError === null) firstError = String(error.code || error.message).slice(0, 300);
    }
    const done = performance.now();
    if (done <= end && now >= warmEnd) {
      if (ok) {
        counts[kind] += 1;
        if (now >= middle) counts.late += 1;
        const bucket = Math.round((done - now) * config.bucketsPerMs);
        latency[bucket] = (latency[bucket] || 0) + 1;
      } else {
        counts.errors += 1;
      }
    }
  }
  await session.close();
} finally {
  await driver.close();
}
console.log(JSON.stringify({ ...counts, firstError, latency }));
