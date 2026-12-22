#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Check that DozerDB sends no telemetry: neither the server nor Browser contacts a host the user did not ask for.

Usage: python3 scripts/outgoing-traffic-check.py [--image dozerdb:calendar-local] [--list-new]

named-hosts        every host the shipped files name, and every component that opens connections, is in the reviewed
                   list scripts/outgoing-hosts.txt. It finds what a short run cannot, such as a report that is sent
                   once a day. --list-new prints the lines to review and add, and does nothing else.
settings           the settings that turn reporting on are off in the image as it ships.
page-policy        Browser's pages may load scripts, styles and fonts from their own server only.
server-lookups     the server, with the usage report's first delay cut to a second, looks up no host at all.
browser-requests   scripts/outgoing-traffic.mjs drives Browser through its screens and records every request.
control            the same server with the usage report turned on does look up Neo4j's host, so server-lookups
                   would have seen it.

Each server gets a name server of its own that records every question and answers that the name does not exist, so
nothing leaves the machine, the control's report included; Browser's outside addresses all lead to a recorder on this
machine. Not seen: what the server sends to a bare IP address, what either sends later than the run and to a host that
was reviewed for another purpose, and what an installed plugin does. Exit status 0 and `RESULT PASS` mean every check
held.
"""
import argparse
import io
from pathlib import Path
import re
import signal
import subprocess
import sys
import tarfile
import threading
import time
import urllib.request
import uuid

import outgoing_hosts
import release_line
import smoke
import wait_limit

ROOT = Path(__file__).resolve().parents[1]
REVIEWED = ROOT / 'scripts/outgoing-hosts.txt'
NAME_SERVER = 'coredns/coredns:1.15.0@sha256:0a9d8c8ddf34347eb59aad9a8784f0710de88d6d112726d11d271f9bc6daca26'
COREFILE = '.:53 {\n  log . "LOOKUP {name}"\n  template ANY ANY {\n    rcode NXDOMAIN\n  }\n}\n'
LOOKUP = re.compile(r'LOOKUP (\S+)')
# Not a wait limit: a download of the name server's image.
PULL_LIMIT = 300
# How long the server runs before its lookups are judged. Browser's session runs meanwhile.
OBSERVED_SECONDS = 45
USAGE_HOST = 'udc.neo4j.com'
SOON = {'internal.dbms.usage_report.initial_delay_ms': '1000'}
PAGE_POLICY = {'script-src': {"'self'"}, 'style-src': {"'self'", "'unsafe-inline'"}, 'font-src': {"'self'"}}
# Settings that sound like reporting, by name or description. One that is on needs a reason here.
REPORTING_NAME = re.compile(r'telemetry|report|analytic|insight|fleet|crash|feedback|consent|udc', re.IGNORECASE)
REPORTING_TEXT = re.compile(r'telemetry|analytics|anonymous|usage data|crash report|\bAura\b', re.IGNORECASE)
MAY_BE_ON = {'server.fleet_discovery.enabled': 'announces the server on the local network only'}
MARKER = 'recorder-self-test.invalid'


def docker(*arguments, **options):
    return subprocess.run(['docker', *arguments], check=True, capture_output=True, text=True,
                          timeout=options.pop('timeout', wait_limit.seconds()), **options).stdout.strip()


def shipped_files(image):
    """(name, bytes) of every file the image adds to its Java base: DozerDB's directory and the entrypoint's."""
    container = docker('create', image)
    try:
        archives = [subprocess.run(['docker', 'cp', f'{container}:{path}', '-'], check=True, capture_output=True,
                                   timeout=wait_limit.seconds()).stdout for path in ('/var/lib/neo4j', '/startup')]
    finally:
        docker('rm', '--volumes', container)
    for archive in archives:
        with tarfile.open(fileobj=io.BytesIO(archive)) as tar:
            for member in tar:
                if member.isfile():
                    yield member.name, tar.extractfile(member).read()


def findings(image):
    found = set()
    for name, data in shipped_files(image):
        found |= outgoing_hosts.scan(name, data)
    assert ('neo4j-udc', USAGE_HOST) in found, f'the scan does not find {USAGE_HOST}, which Neo4j ships'
    return found


class Observed:
    """A server whose name server records what it looks up."""

    def __init__(self, image, settings):
        self.name = 'dozerdb-outgoing-' + uuid.uuid4().hex[:10]
        self.image = image
        self.settings = settings
        self.server = None

    def start(self):
        docker('network', 'create', self.name)
        docker('create', '--name', self.name, '--network', self.name, NAME_SERVER, '-conf', '/Corefile')
        subprocess.run(['docker', 'cp', '-', f'{self.name}:/'], input=self.corefile(), check=True,
                       capture_output=True, timeout=wait_limit.seconds())
        docker('start', self.name)
        address = docker('inspect', '--format', '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}', self.name)
        self.server = smoke.Server('docker', self.image, settings=self.settings, docker_args=[
            '--network', self.name, '--dns', address, '--dns-search', '.'])
        self.server.start()

    @staticmethod
    def corefile():
        packed = io.BytesIO()
        with tarfile.open(fileobj=packed, mode='w') as tar:
            entry = tarfile.TarInfo('Corefile')
            entry.size, entry.mode = len(COREFILE), 0o644
            tar.addfile(entry, io.BytesIO(COREFILE.encode()))
        return packed.getvalue()

    def lookups(self):
        """The names the server asked for. It asks for MARKER first, so an empty answer means it asked for nothing,
        not that nothing was recorded."""
        subprocess.run(['docker', 'exec', self.server.id, 'getent', 'hosts', MARKER], capture_output=True,
                       timeout=wait_limit.seconds())
        log = subprocess.run(['docker', 'logs', self.name], check=True, capture_output=True, text=True,
                             timeout=wait_limit.seconds())
        names = {name.rstrip('.') for name in LOOKUP.findall(log.stdout + log.stderr)}
        assert MARKER in names, 'the name server does not record what this server looks up'
        names.remove(MARKER)
        # A reverse lookup asks the operator's own name server for the name of an address, 0.0.0.0 at a start.
        return sorted(name for name in names if not name.endswith(('.in-addr.arpa', '.ip6.arpa')))

    def close(self):
        try:
            if self.server:
                self.server.close()
        finally:
            subprocess.run(['docker', 'rm', '--force', '--volumes', self.name], capture_output=True)
            subprocess.run(['docker', 'network', 'rm', self.name], capture_output=True)


class Checks:
    def __init__(self, image):
        self.image = image
        self.starts = []
        self.shipped = Observed(image, SOON)
        self.reporting = Observed(image, {**SOON, 'dbms.usage_report.enabled': 'true'})

    def start(self):
        if subprocess.run(['docker', 'image', 'inspect', NAME_SERVER], capture_output=True).returncode:
            docker('pull', '--quiet', NAME_SERVER, timeout=PULL_LIMIT)
        errors = []

        def attempt(observed):
            try:
                observed.start()
            except Exception as error:
                errors.append(error)
        self.starts = [threading.Thread(target=attempt, args=(each,)) for each in (self.shipped, self.reporting)]
        for thread in self.starts:
            thread.start()
        for thread in self.starts:
            thread.join()
        if errors:
            raise errors[0]
        self.ready = time.monotonic()

    def named_hosts(self):
        new, stale = outgoing_hosts.compare(findings(self.image), outgoing_hosts.parse(REVIEWED.read_text()))
        lines = [f'  new, review what it is for: {part} {host}' for part, host in new]
        lines += [f'  no longer shipped, remove the line: {part} {host}' for part, host in stale]
        assert not lines, 'scripts/outgoing-hosts.txt does not match the image\n' + '\n'.join(lines)

    def settings(self):
        rows = self.shipped.server.query('SHOW SETTINGS YIELD name, value, description '
                                         'RETURN name, value, description')[0]['data']
        reporting = {name: value for name, value, text in (row['row'] for row in rows)
                     if REPORTING_NAME.search(name) or REPORTING_TEXT.search(text or '')}
        for name in ('dbms.usage_report.enabled', 'client.allow_telemetry'):
            assert name in reporting, f'{name} is not a setting of this server'
        on = sorted(name for name, value in reporting.items() if value.lower() == 'true' and name not in MAY_BE_ON)
        assert not on, f'on by default, turn off or explain in MAY_BE_ON: {on}'

    def page_policy(self):
        """Browser's pages may load scripts, styles and fonts from their own server only, so the browser itself
        refuses a service that a later release brings back."""
        with urllib.request.urlopen(f'{self.shipped.server.url}/browser/', timeout=wait_limit.request()) as response:
            policy = response.headers['Content-Security-Policy']
        rules = dict(rule.split(None, 1) for rule in (policy or '').split(';') if rule.strip())
        for kind, allowed in PAGE_POLICY.items():
            assert set(rules.get(kind, 'missing').split()) <= allowed, f'{kind} {rules.get(kind)}'

    def browser_requests(self):
        result = subprocess.run(['node', 'scripts/outgoing-traffic.mjs', self.shipped.server.url, smoke.PASSWORD],
                                cwd=ROOT, timeout=2 * wait_limit.seconds())
        assert result.returncode == 0, 'Browser contacts an outside host (above)'

    def server_lookups(self):
        time.sleep(max(0, self.ready + OBSERVED_SECONDS - time.monotonic()))
        lookups = self.shipped.lookups()
        assert not lookups, f'the server looked up {", ".join(lookups)}'

    def control(self):
        def seen():
            lookups = self.reporting.lookups()
            assert USAGE_HOST in lookups, f'the usage report is on and only {lookups} was looked up'
        wait_limit.until(seen, 'the lookup of the usage report')

    def close(self):
        # A start that a signal interrupted goes on in its thread, so what it creates is removed after it.
        for thread in self.starts:
            thread.join()
        try:
            self.shipped.close()
        finally:
            self.reporting.close()


CHECKS = (
    ('named-hosts', Checks.named_hosts),
    ('settings', Checks.settings),
    ('page-policy', Checks.page_policy),
    ('browser-requests', Checks.browser_requests),
    ('control', Checks.control),
    ('server-lookups', Checks.server_lookups),
)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--image', help="the image to check (default: the line manifest's local_image)")
    parser.add_argument('--list-new', action='store_true', help='print the unreviewed hosts as lines for the list')
    args = parser.parse_args(argv)
    image = release_line.default_image(args.image)
    if args.list_new:
        reviewed = outgoing_hosts.parse(REVIEWED.read_text()) if REVIEWED.exists() else {}
        for part, host in outgoing_hosts.compare(findings(image), reviewed)[0]:
            print(f'{part:32} {host:44} {outgoing_hosts.UNREVIEWED}')
        return 0
    # The gate stops a row with SIGTERM: leave through finally, which removes the servers.
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    checks, failures = Checks(image), []
    try:
        checks.start()
        for name, check in CHECKS:
            try:
                check(checks)
                print(f'PASS {name}', flush=True)
            except Exception as error:
                failures.append(name)
                print(f'FAIL {name}: {type(error).__name__}: {error}', flush=True)
    except Exception as error:
        failures.append('start')
        print(f'FAIL start: {type(error).__name__}: {error}', flush=True)
    finally:
        checks.close()
        smoke.release_scratch(not failures)
    print('RESULT', 'PASS' if not failures else f'FAIL ({", ".join(failures)})')
    return 1 if failures else 0


if __name__ == '__main__':
    sys.exit(main())
