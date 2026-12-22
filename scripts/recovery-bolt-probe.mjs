/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
// Runs each [database, statement] pair of a JSON array as one auto-commit query of the user in DOZERDB_PROBE_USER
// (password in DOZERDB_PROBE_PASSWORD) over plaintext Bolt, and prints one JSON array: per statement either its rows
// or the server's error code. A null database opens a session that names none, which the server resolves to the
// user's home database. A failed authentication is reported for every statement.
import { createRequire } from 'node:module';
import { requestLimitSeconds } from './wait_limit.mjs';
const require = createRequire(new URL('../browser/package.json', import.meta.url));
const neo4j = require('neo4j-driver');
const [address, statements] = process.argv.slice(2);
const driver = neo4j.driver(address, neo4j.auth.basic(process.env.DOZERDB_PROBE_USER, process.env.DOZERDB_PROBE_PASSWORD), {
  encrypted: 'ENCRYPTION_OFF',
  // The shared request limit (scripts/wait_limit.mjs), at least the 5 s and 10 s these had.
  connectionTimeout: Math.max(requestLimitSeconds() * 1000, 5000),
  connectionAcquisitionTimeout: Math.max(requestLimitSeconds() * 1000 + 5000, 10000),
  maxTransactionRetryTime: 0,
  disableLosslessIntegers: true
});
const results = [];
try {
  for (const [database, statement] of JSON.parse(statements)) {
    const session = driver.session(database === null ? {} : { database });
    try {
      const result = await session.run(statement);
      results.push({ rows: result.records.map((record) => record.toObject()) });
    } catch (error) {
      results.push({ error: error.code || error.name });
    } finally {
      await session.close();
    }
  }
  console.log(JSON.stringify({ driver: require('neo4j-driver/package.json').version, results }));
} finally {
  await driver.close();
}
