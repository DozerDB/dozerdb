/*
 * Copyright (c) DozerDB
 * ALL RIGHTS RESERVED.
 *
 * DozerDb is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
import fs from 'node:fs';
import https from 'node:https';
import neo4j from 'neo4j-driver';
const cfg = JSON.parse(fs.readFileSync('/state/private.json'));
// One attempt of a probe the host repeats until the wait limit (scripts/oidc_fixture.py await_ready), each run
// bounded there by the request limit. A short attempt keeps that loop turning while the services start.
try {
  await new Promise((resolve, reject) => {
    const req = https.get(`${cfg.idpOrigin}/realms/dozer-fixture/.well-known/openid-configuration`,
      // Not a wait limit: one attempt of the host's readiness loop (above).
      { ca: fs.readFileSync('/state/tls/root.crt'), timeout: 3000 }, res => {
        res.resume(); res.on('end', () => res.statusCode === 200 ? resolve() : reject(new Error('not ready')));
      });
    req.on('error', reject); req.on('timeout', () => req.destroy(new Error('timeout')));
  });
  const driver = neo4j.driver(`bolt://${cfg.dbHost}:${cfg.boltPort}`, neo4j.auth.basic('neo4j', cfg.native.admin), {
    encrypted: 'ENCRYPTION_ON', trust: 'TRUST_CUSTOM_CA_SIGNED_CERTIFICATES',
    // Not a wait limit: one attempt of the host's readiness loop (above).
    trustedCertificates: ['/state/tls/root.crt'], connectionTimeout: 3000, connectionAcquisitionTimeout: 5000
  });
  try { await driver.verifyConnectivity(); } finally { await driver.close(); }
} catch { process.exitCode = 1; }
