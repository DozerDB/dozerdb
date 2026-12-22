#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Check that the published single sign-on demo works: docker/keycloak-sso/docker-compose.yml.

Usage: python3 scripts/sso-quickstart-check.py [--image dozerdb:calendar-local]

Starts the file as it is published, with the image under test, on free host ports and as a Compose project of its
own. scripts/sso-quickstart.mjs then signs in through Keycloak as each demo user and checks what the user may do.
Afterwards the check reads the published ports, starts the demo a second time, which has to keep the certificate, and
takes it down and up again, which has to keep the data too. It then removes the project with its volumes. The Keycloak
image is pulled when it is missing. Exit status 0 and `RESULT PASS` mean that these steps of the guide,
docs/sso-quickstart.md, work; a group changed in Keycloak's console and an edited realm file are not checked.
"""
import argparse
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import uuid

import host_ports
import release_line
import wait_limit

ROOT = Path(__file__).resolve().parents[1]
COMPOSE = ROOT / 'docker/keycloak-sso/docker-compose.yml'
# Not a wait limit: a download of the Keycloak image, several hundred megabytes.
PULL_LIMIT = 600
PORTS = ('DOZERDB_HTTP_PORT', 'DOZERDB_BOLT_PORT', 'KEYCLOAK_PORT')


class Demo:
    def __init__(self, image):
        self.image = image
        self.project = 'dozerdb-sso-quickstart-' + uuid.uuid4().hex[:12]
        self.pick()

    def pick(self):
        self.ports = dict(zip(PORTS, host_ports.pick(len(PORTS))))

    @property
    def origin(self):
        return f"http://localhost:{self.ports['DOZERDB_HTTP_PORT']}"

    @property
    def keycloak(self):
        return f"https://127.0.0.1:{self.ports['KEYCLOAK_PORT']}"

    def compose(self, *arguments, check=True, timeout=None):
        # The published Keycloak version, whatever the caller's environment names.
        inherited = {name: value for name, value in os.environ.items() if name != 'KEYCLOAK_IMAGE'}
        environment = {**inherited, 'DOZERDB_IMAGE': self.image,
                       **{name: str(port) for name, port in self.ports.items()}}
        result = subprocess.run(['docker', 'compose', '--project-name', self.project, '--file', str(COMPOSE),
                                 *arguments], env=environment, capture_output=True, text=True,
                                timeout=timeout or wait_limit.seconds())
        if check and result.returncode:
            if host_ports.in_use(result.stderr):
                raise host_ports.taken(result.stderr)
            raise RuntimeError(f'docker compose {arguments[0]} failed: {result.stderr.strip()[-2000:]}')
        return result.stdout

    def up(self):
        # Two servers start one after the other; Compose gets the time to report its own limit.
        limit = int(2 * wait_limit.seconds(at_least=150))
        self.compose('up', '--detach', '--wait', '--wait-timeout', str(limit), timeout=limit + wait_limit.request())

    def launch(self):
        try:
            self.up()
        except host_ports.PortInUse:
            self.remove()
            raise

    def start(self):
        self.compose('pull', '--quiet', '--policy', 'missing', 'keycloak', timeout=PULL_LIMIT)
        host_ports.retry(self.launch, self.pick)
        print(f'RUNNING {self.origin} {self.keycloak}', flush=True)

    def remove(self):
        self.compose('down', '--volumes', '--remove-orphans')

    def certificate(self):
        return self.compose('exec', '-T', 'keycloak', 'cat', '/tls/tls.crt')

    def sign_ins(self):
        """The Browser scenarios, each printing its own PASS or FAIL line."""
        result = subprocess.run(['node', 'scripts/sso-quickstart.mjs', self.origin, self.keycloak], cwd=ROOT,
                                timeout=4 * wait_limit.seconds())
        assert result.returncode == 0, 'a sign-in scenario failed (above)'

    def loopback_only(self):
        rows = [json.loads(line) for line in self.compose('ps', '--format', 'json').splitlines()]
        addresses = {port['URL'] for row in rows for port in row['Publishers'] or () if port['PublishedPort']}
        assert addresses == {'127.0.0.1'}, f'published on {sorted(addresses)}'

    def named_volumes_only(self):
        """docker compose down leaves an unnamed volume behind, which the guide does not mention."""
        containers = self.compose('ps', '--all', '--quiet').split()
        volumes = subprocess.run(['docker', 'inspect', '--format',
                                  '{{range .Mounts}}{{if eq .Type "volume"}}{{println .Name}}{{end}}{{end}}',
                                  *containers], check=True, capture_output=True, text=True,
                                 timeout=wait_limit.seconds()).stdout.split()
        unnamed = [name for name in volumes if not name.startswith(self.project)]
        assert volumes and not unnamed, f'unnamed volumes: {unnamed}'

    def second_start(self):
        # The certificates service runs again on every start, also beside servers that are already up.
        before = self.certificate()
        self.up()
        assert self.certificate() == before, 'the second start replaced the certificate'

    def demo_nodes(self):
        return self.compose('exec', '-T', 'dozerdb', 'cypher-shell', '-u', 'neo4j', '-p', 'demo-password',
                            '--format', 'plain', 'MATCH (n:Demo) RETURN count(n)').split()[-1]

    def down_and_up(self):
        before = self.certificate(), self.demo_nodes()
        assert before[1] != '0', 'the sign-ins left no data to keep'
        self.compose('down')
        self.up()
        assert (self.certificate(), self.demo_nodes()) == before, 'down and up lost the certificate or the data'


CHECKS = (
    ('sign-ins', Demo.sign_ins),
    ('ports-published-on-loopback-only', Demo.loopback_only),
    ('named-volumes-only', Demo.named_volumes_only),
    ('second-start-keeps-the-certificate', Demo.second_start),
    ('down-and-up-keeps-the-data-and-the-certificate', Demo.down_and_up),
)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--image', help="the image to check (default: the line manifest's local_image)")
    args = parser.parse_args(argv)
    # The gate stops a row with SIGTERM: leave through finally, which removes the demo.
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    demo = Demo(release_line.default_image(args.image))
    failures = []
    try:
        demo.start()
        for name, check in CHECKS:
            try:
                check(demo)
                print(f'PASS {name}', flush=True)
            except Exception as error:
                failures.append(name)
                print(f'FAIL {name}: {type(error).__name__}: {error}', flush=True)
        if failures:
            print(demo.compose('logs', '--no-color', '--tail', '60', check=False), flush=True)
    except Exception as error:
        failures.append('start')
        print(f'FAIL start: {type(error).__name__}: {error}', flush=True)
        print(demo.compose('logs', '--no-color', '--tail', '60', check=False), flush=True)
    finally:
        demo.remove()
    print('RESULT', 'PASS' if not failures else f'FAIL ({", ".join(failures)})')
    return 1 if failures else 0


if __name__ == '__main__':
    sys.exit(main())
