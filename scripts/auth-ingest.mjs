/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
// A fixed number of rows over one authenticated Bolt connection. The caller verifies the committed data
// independently over HTTP after the measured window. No transaction retries or result streaming across batches.
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { performance } from 'node:perf_hooks';

export async function load(run, path, rows, size, integer) {
  let committed = 0;
  let batches = 0;
  let errors = 0;
  const start = performance.now();
  if (path === 'csv') {
    // REPORT STATUS counts the inner transactions. ON ERROR BREAK exposes any failed batch in that report.
    const result = await run(`
      LOAD CSV FROM 'file:///auth-ingest.csv' AS line
      CALL (line) { CREATE (:AuthIngest {id: toInteger(line[0])}) }
      IN TRANSACTIONS OF ${size} ROWS ON ERROR BREAK REPORT STATUS AS s
      RETURN count(DISTINCT s.transactionId) AS batches,
             count(CASE WHEN s.committed = true THEN 1 END) AS committed,
             count(s.errorMessage) AS errors`);
    ({ committed, batches, errors } = result.records[0].toObject());
  } else if (path === 'driver') {
    for (let offset = 0; offset < rows; offset += size) {
      const ids = Array.from({ length: Math.min(size, rows - offset) }, (_, i) => integer(offset + i));
      const result = await run('UNWIND $ids AS id CREATE (:AuthIngest {id: id})', { ids });
      committed += result.summary.counters.updates().nodesCreated;
      batches++;
    }
  } else {
    throw Error('unknown ingestion path');
  }
  const seconds = (performance.now() - start) / 1000;
  if (committed !== rows || batches !== Math.ceil(rows / size) || errors !== 0) {
    throw Error(`incomplete ingestion: ${committed} rows, ${batches} batches, ${errors} errors`);
  }
  return { committed, batches, errors, seconds, rows_per_second: rows / seconds };
}

if (import.meta.main) {
  const require = createRequire(new URL('../browser/package.json', import.meta.url));
  const neo4j = require('neo4j-driver');
  const { url, password, path, rows, size } = JSON.parse(readFileSync(0, 'utf8'));
  const driver = neo4j.driver(url, neo4j.auth.basic('neo4j', password), {
    encrypted: 'ENCRYPTION_OFF',
    maxConnectionPoolSize: 1,
    disableLosslessIntegers: true
  });
  const session = driver.session({ database: 'neo4j' });
  try {
    await session.run('RETURN 1');
    const result = await load(session.run.bind(session), path, rows, size, neo4j.int);
    console.log(JSON.stringify(result));
  } finally {
    await session.close();
    await driver.close();
  }
}
