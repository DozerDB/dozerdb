# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Ephemeral independent test CA, intermediate and server certificates; never production credentials."""
import datetime
import os
from pathlib import Path
import shutil
import subprocess


def command(*args):
    return subprocess.run([str(a) for a in args], check=True, capture_output=True, text=True).stdout


class Certificates:
    def __init__(self, directory):
        self.directory = Path(directory)
        self.directory.mkdir(parents=True, mode=0o700)
        self.openssl = os.environ.get('OPENSSL', shutil.which('openssl'))
        if not self.openssl:
            raise RuntimeError('OpenSSL is required for ephemeral TLS fixtures')
        self.version = command(self.openssl, 'version').strip()
        self.root = self.directory / 'root.crt'
        self.intermediate = self.directory / 'intermediate.crt'
        self._key('root')
        command(self.openssl, 'req', '-new', '-x509', '-key', self.directory / 'root.key',
                '-out', self.root, '-days', '30', '-subj', '/CN=DozerDB isolated test CA',
                '-addext', 'basicConstraints=critical,CA:TRUE,pathlen:1',
                '-addext', 'keyUsage=critical,keyCertSign,cRLSign')
        self._key('intermediate')
        command(self.openssl, 'req', '-new', '-key', self.directory / 'intermediate.key',
                '-out', self.directory / 'intermediate.csr', '-subj', '/CN=DozerDB isolated intermediate')
        ext = self.directory / 'intermediate.ext'
        ext.write_text('basicConstraints=critical,CA:TRUE,pathlen:0\nkeyUsage=critical,keyCertSign,cRLSign\n')
        command(self.openssl, 'x509', '-req', '-in', self.directory / 'intermediate.csr',
                '-CA', self.root, '-CAkey', self.directory / 'root.key', '-CAcreateserial',
                '-out', self.intermediate, '-days', '20', '-extfile', ext)
        (self.directory / 'index').touch()
        (self.directory / 'serial').write_text('1000\n')

    def _key(self, name):
        key = self.directory / (name + '.key')
        command(self.openssl, 'genpkey', '-algorithm', 'EC', '-pkeyopt', 'ec_paramgen_curve:prime256v1', '-out', key)
        key.chmod(0o600)
        return key

    def issue(self, name, hostname='localhost', expired=False):
        key = self._key(name)
        csr = self.directory / (name + '.csr')
        leaf = self.directory / (name + '.leaf.crt')
        chain = self.directory / (name + '.crt')
        command(self.openssl, 'req', '-new', '-key', key, '-out', csr, '-subj', '/CN=' + hostname)
        config = self.directory / (name + '.cnf')
        config.write_text(f"""[ca]
default_ca=fixture
[fixture]
database={self.directory / 'index'}
serial={self.directory / 'serial'}
new_certs_dir={self.directory}
certificate={self.intermediate}
private_key={self.directory / 'intermediate.key'}
default_md=sha256
policy=subject
x509_extensions=server
unique_subject=no
[subject]
commonName=supplied
[server]
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature
extendedKeyUsage=serverAuth
subjectAltName=DNS:{hostname}
""")
        now = datetime.datetime.now(datetime.timezone.utc)
        start = '20000101000000Z' if expired else (now - datetime.timedelta(days=1)).strftime('%Y%m%d%H%M%SZ')
        end = '20000102000000Z' if expired else (now + datetime.timedelta(days=7)).strftime('%Y%m%d%H%M%SZ')
        command(self.openssl, 'ca', '-batch', '-notext', '-config', config, '-in', csr,
                '-out', leaf, '-startdate', start, '-enddate', end)
        chain.write_bytes(leaf.read_bytes() + self.intermediate.read_bytes())
        return chain, key, leaf
