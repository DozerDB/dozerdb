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
import { execFileSync } from 'node:child_process';
const cfg = JSON.parse(fs.readFileSync('/state/private.json'));
process.umask(0o077);
fs.mkdirSync('/state/tls');
process.chdir('/state/tls');
const openssl = (...args) => execFileSync('openssl', args, { stdio: 'pipe' });
openssl('req', '-new', '-x509', '-newkey', 'rsa:3072', '-nodes', '-keyout', 'root.key', '-out', 'root.crt',
  '-days', '7', '-subj', '/CN=DozerDB isolated fixture CA', '-addext', 'basicConstraints=critical,CA:TRUE',
  '-addext', 'keyUsage=critical,keyCertSign,cRLSign');
for (const [name, hostname] of [['idp', cfg.idpHost], ['db', cfg.dbHost]]) {
  fs.mkdirSync(name);
  openssl('req', '-new', '-newkey', 'rsa:2048', '-nodes', '-keyout', `${name}/private.key`,
    '-out', `${name}.csr`, '-subj', `/CN=${hostname}`);
  fs.writeFileSync(`${name}.ext`, `basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\nsubjectAltName=DNS:${hostname}\n`);
  openssl('x509', '-req', '-in', `${name}.csr`, '-CA', 'root.crt', '-CAkey', 'root.key', '-CAcreateserial',
    '-out', `${name}/public.crt`, '-days', '3', '-extfile', `${name}.ext`);
  // Service-specific mounts contain only that service's leaf/key, never CA signing keys.
  fs.chmodSync(name, 0o755); fs.chmodSync(`${name}/private.key`, 0o644); fs.chmodSync(`${name}/public.crt`, 0o644);
}
fs.chmodSync('root.crt', 0o644);
// Parent state remains mode 0700 on the host; imported files are mounted individually/read-only.
fs.chmodSync('/state/import', 0o755);
fs.chmodSync('/state/import/dozer-fixture-realm.json', 0o644);
