/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import { createRequire } from 'node:module';
import { requestLimitSeconds } from './wait_limit.mjs';
const require = createRequire(new URL('../browser/package.json', import.meta.url));
const neo4j = require('neo4j-driver');
const [address, ca, mode = 'tls'] = process.argv.slice(2);
const driver = neo4j.driver(address, neo4j.auth.basic('neo4j', process.env.DOZERDB_TEST_PASSWORD), {
  encrypted: mode === 'plaintext' ? 'ENCRYPTION_OFF' : 'ENCRYPTION_ON',
  ...(mode === 'plaintext' ? {} : { trust: 'TRUST_CUSTOM_CA_SIGNED_CERTIFICATES', trustedCertificates: [ca] }),
  // The shared request limit (scripts/wait_limit.mjs), at least the 3 s and 5 s these had.
  connectionTimeout: Math.max(requestLimitSeconds() * 1000, 3000),
  connectionAcquisitionTimeout: Math.max(requestLimitSeconds() * 1000 + 2000, 5000),
  maxTransactionRetryTime: 0
});
try {
  const session = driver.session({ database: 'neo4j' });
  try {
    const result = await session.run('RETURN 42 AS answer');
    if (result.records[0].get('answer').toNumber() !== 42) throw new Error('Unexpected query result');
    console.log(JSON.stringify({ result: 'authenticated query', driver: require('neo4j-driver/package.json').version }));
  } finally {
    await session.close();
  }
} catch (error) {
  console.error(`${error.code || error.name}: ${error.message}`);
  process.exitCode = 1;
} finally {
  await driver.close();
}
