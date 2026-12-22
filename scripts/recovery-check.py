#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Packaged security recovery and hardened packaging, invoked by the release gate; no Enterprise fixture.

Recovery, on every delivery form (plugin, distribution, docker): an installation created with authentication off is
started with authentication on and nothing else changed, where every account keeps its access and is named as
unreviewed, then narrowed to enforced roles through the explicit plan, given a custom denial and two users linked to an identity
provider, then backed up offline (neo4j-admin
database dump of system and neo4j, which is the whole backup) and loaded into a fresh installation whose
own bootstrap password differs. Real HTTP and Bolt clients then check that the restored server keeps the policy, the
credentials, the provider links and every denial: a limited user stays limited. The migration and the protected
schema change are read from the origin's security log; the restored server replays nothing into its own log and
writes its next policy change there with the restored revision continued.

Packaging, on the Docker image: no world-writable file and no set-user-ID or set-group-ID file, no build tools, a
product the server cannot modify, runtime folders closed to other users, Neo4j's umask by default and 0027 with the
hardened profile, no secret variable in the environment of any process of the running container (the first process
among them, as root and under --user) and no setting variable at all with the hardened profile, a root start's
configuration owned by root and read-only for the server, no write or change of owner by root through a link the
server's user can plant (/data/dbms, a plugin's file in /plugins, dump-config's /conf), the supported user ID modes
(Neo4j's documented --user form with only /data and /logs mounted among them), an explicit refusal of a user ID that
cannot write, a restart with certificates mounted read-only, a NEO4J_CONF folder honoured as a read-only source whose
whole tree is read with the server user's rights and copied with links followed (the layout of Neo4j's Helm chart,
with a neo4j.conf directory of one file per setting, as root and under --user) or the start refused (a broken link, a
special file, an unreadable entry, a file only root can read, a setting the server would not read, a folder that
contains or lies inside the configuration) with no secret file and no copying environment in the copy and with
Kubernetes service-link variables ignored, a /conf file that cannot be copied refused, a ConfigMap-shaped /conf that
starts by default, the hardened profile's stricter reading of /conf (the tree kept, links followed, a broken link, a
special file and a profile set only in a sub-folder refused) and its refusal of a link or multi-link file among the
image's configuration files (as root and under --user), a configuration closed to other users, private directories
reused across restarts and kept for another container sharing /tmp, a hard link to the product never handed to the
server, no password or secret-file value printed or passed on a command line, the
bootstrap password change, the refusal of authentication off in the hardened profile, and a Bolt shutdown quiet
period given as a variable with the hardened profile kept in place of the image's default, docker stop then still
ending with a complete shutdown. The archives are inspected
statically: the Unix archive's modes and the Windows archive's layout, with no Windows runtime claim. The evidence
file records the identity of the artifacts, the image, its JVM, its operating-system packages and its bundled JARs."""
import argparse
import base64
import hashlib
import io
import json
import os
from pathlib import Path
import platform
import re
import shlex
import shutil
import subprocess
import sys
import tarfile
import time
import urllib.error
import urllib.request
import uuid
from zipfile import ZipFile

import dockerfile
import host_ports
import release_line
import smoke
import tls_fixtures
import wait_limit
from probes import Probes

OBSERVATIONS = []
# Every container and named volume this run creates, and the anonymous volumes of its containers; listed again at the
# end so that the evidence records what was actually left behind.
CONTAINERS, VOLUMES = set(), set()
BOOTSTRAP_PASSWORD = 'Restore-bootstrap-pass'  # the restored installation's own initial password, never accepted
ACCOUNTS = {'limited': 'Limited-pass-check', 'observer': 'Observer-pass-check', 'dormant': 'Dormant-pass-check'}
# Users linked to an external identity: linkedlocal also has a native password, linkedonly has none. On this server
# (native provider only, local users not required) the links are stored without effect; a restore must keep them
# exactly and must not let either account gain access through them.
LINKED_PASSWORD = 'Linked-local-pass'
LINKS = {('linkedlocal', 'oidc-corp', 'corp-subject-local'), ('linkedonly', 'oidc-corp', 'corp-subject-only')}
FORBIDDEN = 'Neo.ClientError.Security.Forbidden'
UNAUTHORIZED = 'Neo.ClientError.Security.Unauthorized'
# What each account may do after the reviewed migration plus the custom denial, as Bolt statements and their
# expected outcome: rows, or the server's error code. The admin rows are the positive controls.
ENFORCEMENT = (
    ('neo4j', smoke.PASSWORD, (
        ('neo4j', 'MATCH (n) RETURN count(n) AS c', [{'c': 3}]),
        ('system', 'SHOW CURRENT USER YIELD user RETURN user', [{'user': 'neo4j'}]),
    )),
    ('limited', ACCOUNTS['limited'], (
        ('neo4j', 'MATCH (n:Public) RETURN count(n) AS c', [{'c': 2}]),
        ('neo4j', 'MATCH (n:Secret) RETURN count(n) AS c', [{'c': 0}]),
        ('neo4j', 'MATCH (n) RETURN count(n) AS c', [{'c': 2}]),
        ('neo4j', 'CREATE (:Public {id: 99})', FORBIDDEN),
        ('system', "CREATE USER intruder SET PASSWORD 'intruder-pass-check'", FORBIDDEN),
        ('system', 'GRANT ROLE admin TO limited', FORBIDDEN),
        ('system', 'REVOKE ROLE nosecret FROM limited', FORBIDDEN),
    )),
    ('observer', ACCOUNTS['observer'], (
        ('neo4j', 'MATCH (n) RETURN count(n) AS c', [{'c': 0}]),
        ('neo4j', 'CREATE (:Public {id: 98})', FORBIDDEN),
    )),
    ('dormant', ACCOUNTS['dormant'], (
        ('neo4j', 'RETURN 1 AS one', UNAUTHORIZED),
    )),
    ('linkedlocal', LINKED_PASSWORD, (
        ('neo4j', 'MATCH (n) RETURN count(n) AS c', [{'c': 2}]),
        ('neo4j', 'MATCH (n:Secret) RETURN count(n) AS c', [{'c': 0}]),
        ('system', 'GRANT ROLE admin TO linkedlocal', FORBIDDEN),
    )),
    # No native credential: a password, even the linked user's name or another account's, never signs it in.
    ('linkedonly', LINKED_PASSWORD, (
        ('neo4j', 'RETURN 1 AS one', UNAUTHORIZED),
    )),
)
SNAPSHOT = {
    'users': ('system', 'SHOW USERS YIELD user, roles, suspended, passwordChangeRequired, home '
                        'RETURN user, roles, suspended, passwordChangeRequired, home ORDER BY user'),
    'auth': ('system', 'SHOW USERS WITH AUTH YIELD user, provider, auth RETURN user, provider, auth '
                       'ORDER BY user, provider'),
    'roles': ('system', 'SHOW ROLES YIELD role RETURN role ORDER BY role'),
    'privileges': ('system', 'SHOW PRIVILEGES AS COMMANDS YIELD command RETURN command ORDER BY command'),
    'graph': ('neo4j', 'MATCH (n) RETURN labels(n) AS labels, n.id AS id ORDER BY id'),
    'index': ('neo4j', "SHOW INDEXES YIELD name WHERE name = 'recovery_probe' RETURN name"),
}


class EvidenceProbes(Probes):
    selected = ()  # packaging probe names given with --probe; empty runs every probe

    def run(self, name, check):
        if self.selected and self.form == 'docker-packaging' and name not in self.selected:
            self.skip(name, 'not selected with --probe')
            OBSERVATIONS.append({'form': self.form, 'scenario': name, 'status': 'SKIP', 'elapsed_seconds': 0})
            return True
        started = time.monotonic()
        passed = super().run(name, check)
        OBSERVATIONS.append({'form': self.form, 'scenario': name, 'status': 'PASS' if passed else 'FAIL',
                             'elapsed_seconds': round(time.monotonic() - started, 3)})
        return passed


def docker(*args, check=True, **kwargs):
    return subprocess.run(['docker', *map(str, args)], check=check, capture_output=True, text=True, **kwargs)


def grace(seconds):
    """The --timeout of a docker stop or restart: the time a server has to stop before it is killed, the wait
    limit and never less than seconds."""
    return str(round(wait_limit.seconds(at_least=seconds)))


def track_volumes(container):
    """Remember the volumes a container uses before it is removed with them."""
    mounts = docker('inspect', '--format', '{{range .Mounts}}{{if eq .Type "volume"}}{{.Name}} {{end}}{{end}}',
                    container, check=False).stdout.split()
    VOLUMES.update(mounts)


def remaining():
    """The containers and volumes of this run that still exist."""
    containers = set(docker('ps', '--all', '--format', '{{.Names}}').stdout.split())
    volumes = set(docker('volume', 'ls', '--format', '{{.Name}}').stdout.split())
    return {'containers': sorted(CONTAINERS & containers), 'volumes': sorted(VOLUMES & volumes)}


def http(server, statements, user='neo4j', password=smoke.PASSWORD):
    """The HTTP API's response to statements ([database, statement] pairs, one transaction each) as user: per
    statement its rows as dicts, or the first error code."""
    token = base64.b64encode(f'{user}:{password}'.encode()).decode()
    results = []
    for database, statement in statements:
        request = urllib.request.Request(f'{server.url}/db/{database}/tx/commit',
                                         data=json.dumps({'statements': [{'statement': statement}]}).encode(),
                                         headers={'Content-Type': 'application/json', 'Authorization': 'Basic ' + token})
        try:
            with urllib.request.urlopen(request, timeout=wait_limit.request(at_least=30)) as response:
                body = json.loads(response.read())
        except urllib.error.HTTPError as error:
            try:
                errors = json.loads(error.read()).get('errors') or []
            except ValueError:
                errors = []
            results.append({'error': errors[0]['code'] if errors else f'HTTP {error.code}'})
            continue
        if body['errors']:
            results.append({'error': body['errors'][0]['code']})
        else:
            columns = body['results'][0]['columns']
            results.append({'rows': [dict(zip(columns, row['row'])) for row in body['results'][0]['data']]})
    return results


def admin(server, *statements):
    """Run statements as the administrator over HTTP; every one must succeed."""
    results = http(server, statements)
    failed = [(s, r['error']) for s, r in zip(statements, results) if 'error' in r]
    assert not failed, f'administration failed: {failed}'
    return [r['rows'] for r in results]


def bolt(server, user, password, statements):
    """Run statements as user over Bolt with the JavaScript driver; per statement its rows or its error code."""
    result = subprocess.run(['node', str(smoke.ROOT / 'scripts/recovery-bolt-probe.mjs'), f'bolt://127.0.0.1:{server.bolt}',
                             json.dumps([[d, s] for d, s in statements])],
                            env={**os.environ, 'DOZERDB_PROBE_USER': user, 'DOZERDB_PROBE_PASSWORD': password},
                            capture_output=True, text=True, timeout=wait_limit.seconds(at_least=120))
    assert result.returncode == 0, result.stderr
    return json.loads(result.stdout)


def snapshot(server):
    """The security state and data of a server as the administrator sees them over HTTP."""
    rows = dict(zip(SNAPSHOT, admin(server, *SNAPSHOT.values())))
    for user in rows['users']:
        user['roles'] = sorted(user['roles'])
    return rows


def enforcement(server):
    """What every account observes over Bolt; each outcome must be the expected one."""
    observed, wrong, driver = {}, [], None
    for user, password, cases in ENFORCEMENT:
        answer = bolt(server, user, password, [(database, statement) for database, statement, _ in cases])
        driver = answer['driver']
        observed[user] = answer['results']
        for (database, statement, expected), outcome in zip(cases, answer['results']):
            actual = outcome.get('error', outcome.get('rows'))
            if actual != expected:
                wrong.append(f'{user} on {database}: {statement!r} gave {actual}, expected {expected}')
    assert not wrong, '; '.join(wrong)
    return observed, driver


class Installation(smoke.Server):
    """One installation of a delivery form that can be stopped, reconfigured, refused, dumped and loaded."""

    def __init__(self, mode, image, settings=None, docker_args=()):
        super().__init__(mode, image, docker_args=docker_args, settings=settings)
        self.backup = None
        if mode == 'docker':
            CONTAINERS.add(self.id)
            VOLUMES.update((self.id, f'{self.id}-backup'))

    def configure(self, settings):
        """Change settings for the next start: neo4j.conf of an archive, NEO4J_* variables of a container."""
        self.settings.update(settings)
        if self.mode != 'docker':
            conf = self.home / 'conf/neo4j.conf'
            text = '\n'.join(line for line in conf.read_text().splitlines()
                             if line.split('=', 1)[0].strip() not in settings)
            conf.write_text(text + '\n' + '\n'.join(f'{k}={v}' for k, v in settings.items()) + '\n')

    def stop(self):
        """Stop the server and keep its data: the process, or the container (its anonymous volumes go with it)."""
        if self.mode == 'docker':
            if self.container:
                with (self.work / 'docker.log').open('ab') as log:
                    subprocess.run(['docker', 'logs', self.id], stdout=log, stderr=subprocess.STDOUT)
                track_volumes(self.id)
                # A stop past its grace time is a kill, an unclean stop before the offline steps that follow.
                docker('stop', '--timeout', grace(45), self.id)
                docker('rm', '--force', '--volumes', self.id)
                self.container = False
        else:
            self.stop_process()

    def environment(self):
        """The docker run arguments of every container of this installation."""
        return ['--env', 'NEO4J_server_memory_heap_max__size=512m', '--env', 'NEO4J_server_memory_pagecache_size=128m',
                *smoke.env_args(self.settings)]

    def refused_start(self, expected):
        """Start the server, which must exit with a failure whose output names expected."""
        if self.mode == 'docker':
            # Named, so that a server that starts instead of refusing is removed and not left running.
            name = f'{self.id}-refused'
            CONTAINERS.add(name)
            try:
                result = docker('run', '--rm', '--name', name, '--volume', f'{self.id}:/data', *self.environment(),
                                self.image, check=False, timeout=wait_limit.seconds(at_least=240))
            except subprocess.TimeoutExpired:
                track_volumes(name)
                docker('rm', '--force', '--volumes', name, check=False)
                raise AssertionError('server started although it must refuse') from None
        else:
            result = subprocess.run([str(self.home / 'bin/neo4j'), 'console'], cwd=self.home, capture_output=True,
                                    text=True, timeout=wait_limit.seconds(at_least=240))
        output = result.stdout + result.stderr
        assert result.returncode != 0, 'server started although it must refuse'
        assert expected in output, f'refusal without {expected!r}: {output[-1500:]}'
        return f'refused (exit {result.returncode}) naming {expected}'

    def data_file(self, relative):
        """The contents of a file below the installation's data directory."""
        if self.mode == 'docker':
            return docker('run', '--rm', '--volume', f'{self.id}:/data', '--entrypoint', 'cat', self.image,
                          f'/data/{relative}').stdout
        return (self.home / 'data' / relative).read_text()

    def write_data_file(self, relative, text):
        if self.mode == 'docker':
            subprocess.run(['docker', 'run', '--rm', '-i', '--volume', f'{self.id}:/data', '--entrypoint', 'sh',
                            self.image, '-c', f'cat > /data/{relative} && chown neo4j:neo4j /data/{relative}'],
                           input=text, text=True, check=True, capture_output=True)
        else:
            (self.home / 'data' / relative).write_text(text)

    def admin_tool(self, *args, volumes=()):
        """Run neo4j-admin offline against this installation's data."""
        if self.mode == 'docker':
            mounts = [arg for volume in (f'{self.id}:/data', *volumes) for arg in ('--volume', volume)]
            return docker('run', '--rm', *mounts, self.image, 'neo4j-admin', *args,
                          timeout=wait_limit.seconds(at_least=600)).stdout
        return subprocess.run([str(self.home / 'bin/neo4j-admin'), *map(str, args)], cwd=self.home, check=True,
                              capture_output=True, text=True, timeout=wait_limit.seconds(at_least=600)).stdout

    def dump(self):
        """The offline backup: a dump of system and neo4j, and nothing else."""
        if self.mode == 'docker':
            self.backup = f'{self.id}-backup'
            docker('volume', 'create', self.backup)
            docker('run', '--rm', '--volume', f'{self.backup}:/backups', '--entrypoint', 'chown', self.image,
                   'neo4j:neo4j', '/backups')
            for database in ('system', 'neo4j'):
                self.admin_tool('database', 'dump', database, '--to-path=/backups', volumes=(f'{self.backup}:/backups',))
            listing = docker('run', '--rm', '--volume', f'{self.backup}:/backups', '--entrypoint', 'ls', self.image,
                             '/backups').stdout.split()
        else:
            self.backup = self.work / 'backup'
            self.backup.mkdir()
            for database in ('system', 'neo4j'):
                self.admin_tool('database', 'dump', database, f'--to-path={self.backup}')
            listing = sorted(p.name for p in self.backup.iterdir())
        assert listing == ['neo4j.dump', 'system.dump'], listing
        return listing

    def load(self, backup):
        """Load a backup into this installation before its first start."""
        if self.mode == 'docker':
            docker('volume', 'create', self.id)
            self.volume = True
            for database in ('system', 'neo4j'):
                self.admin_tool('database', 'load', database, '--from-path=/backups', '--overwrite-destination=true',
                                volumes=(f'{backup}:/backups:ro',))
        else:
            for database in ('system', 'neo4j'):
                self.admin_tool('database', 'load', database, f'--from-path={backup}', '--overwrite-destination=true')

    def server_log(self, name):
        """A file of the server's log directory, such as security.log or debug.log."""
        if self.mode == 'docker':
            return self.exec('cat', f'/logs/{name}')
        return (self.home / 'logs' / name).read_text()

    def security_log(self):
        return self.server_log('security.log')

    def close(self):
        if self.mode == 'docker' and self.container:
            track_volumes(self.id)
        super().close()
        if self.mode == 'docker' and self.backup:
            docker('volume', 'rm', self.backup, check=False)


def migrate(origin):
    """Create an installation the way an earlier release left it (authentication off, native users with full access)
    and start it with authentication on and nothing else changed: every account keeps its reads, writes and
    administration, and is named as unreviewed. Then narrow it with a reviewed plan: limited reads, observer has only
    PUBLIC, dormant is suspended."""
    origin.start()
    admin(origin, ('neo4j', "CREATE (:Public {id: 1}), (:Public {id: 2}), (:Secret {id: 3})"),
          *[('system', f"CREATE USER {user} SET PASSWORD '{password}' CHANGE NOT REQUIRED")
            for user, password in ACCOUNTS.items()])
    origin.stop()
    origin.configure({'dbms.security.auth_enabled': 'true'})
    origin.start()
    work = (('neo4j', 'MATCH (n) RETURN count(n) AS c'), ('neo4j', 'CREATE (:KeptProbe)'),
            ('neo4j', 'MATCH (n:KeptProbe) DELETE n'), ('system', 'SHOW USERS YIELD user RETURN count(user) AS c'))
    expected = [[{'c': 3}], [], [], [{'c': len(ACCOUNTS) + 1}]]
    for user, password in ACCOUNTS.items():
        over_http = [result.get('rows', result.get('error')) for result in http(origin, work, user, password)]
        assert over_http == expected, f'{user} over HTTP after the upgrade: {over_http}'
        over_bolt = [result.get('rows', result.get('error')) for result in bolt(origin, user, password, work)['results']]
        assert over_bolt == expected, f'{user} over Bolt after the upgrade: {over_bolt}'
    log = origin.security_log()
    for user in ('neo4j', *ACCOUNTS):
        for action, level in (('UPGRADE_GRANT_ADMIN', 'INFO'), ('UPGRADE_ACCESS_UNREVIEWED', 'WARN')):
            named = [line for line in log.splitlines()
                     if f'action={action} ' in line and line.endswith(f' account={user}') and level in line]
            assert len(named) == 1, f'{action} for {user}: {named}'
    origin.stop()
    report = json.loads(origin.data_file('dbms/dozerdb-security-preflight.json'))
    kept = {identity['name']: (identity['currentRoles'], identity['keptByUpgradeUnreviewed'])
            for identity in report['identities']}
    assert kept == {user: (['admin'], True) for user in ('neo4j', *ACCOUNTS)}, kept
    plan = {'format': 'dozerdb-security-migration/1', 'installation': report['installation'],
            'inventory': report['inventory'], 'recoveryAdministrator': 'neo4j',
            'identities': {'neo4j': {'roles': ['admin']}, 'limited': {'roles': ['reader']},
                           'observer': {'disposition': 'PUBLIC_ONLY'}, 'dormant': {'disposition': 'SUSPENDED'}}}
    origin.write_data_file('dbms/dozerdb-security-migration.json', json.dumps(plan))
    origin.start()
    assert 'action=UPGRADE_ACCESS_UNREVIEWED' not in origin.security_log().replace(log, '', 1), \
        'an account is still named as unreviewed after the plan'
    return (f'{len(ACCOUNTS)} accounts read, wrote and administered over HTTP and Bolt with unchanged configuration; '
            f'{len(kept)} named as unreviewed administrators; then narrowed by the reviewed plan')


def protect(origin):
    """After conversion: a custom role whose denial hides Secret nodes from limited, two users linked to an external
    identity, and a schema change, which is written to the security log."""
    admin(origin, ('system', 'CREATE ROLE nosecret'),
          ('system', 'DENY MATCH {*} ON GRAPH neo4j NODES Secret TO nosecret'),
          ('system', 'GRANT ROLE nosecret TO limited'),
          ('system', "CREATE USER linkedlocal SET AUTH 'native' {SET PASSWORD '" + LINKED_PASSWORD + "' "
                     "SET PASSWORD CHANGE NOT REQUIRED} SET AUTH 'oidc-corp' {SET ID 'corp-subject-local'}"),
          ('system', "CREATE USER linkedonly SET AUTH 'oidc-corp' {SET ID 'corp-subject-only'}"),
          ('system', 'GRANT ROLE reader, nosecret TO linkedlocal'),
          ('system', 'GRANT ROLE nosecret TO linkedonly'),
          ('neo4j', 'CREATE INDEX recovery_probe FOR (n:Public) ON (n.id)'))
    deadline = wait_limit.deadline(at_least=60)
    while admin(origin, SNAPSHOT['index'])[0] == []:
        assert time.monotonic() < deadline, 'index recovery_probe missing'
        time.sleep(1)


def recovery_checks(form, image, record):
    probes = EvidenceProbes(form)
    origin = target = None
    try:
        origin = Installation(form, image, settings={'dbms.security.auth_enabled': 'false'})
        if not probes.run('legacy-install-keeps-access-then-plan', lambda: migrate(origin)):
            return probes.failures
        if not probes.run('origin-policy', lambda: protect(origin) or 'custom denial and protected index created'):
            return probes.failures
        before = {}

        def observe_origin():
            before['enforcement'], before['driver'] = enforcement(origin)
            before['snapshot'] = snapshot(origin)
            # The migration and the schema change are security log entries of this start; nothing is stored.
            log = origin.security_log()
            before['policy_events'] = policy_events(log)
            actions = [event['action'] for event in before['policy_events']]
            assert 'MIGRATE_POLICY' in actions and actions.count('MIGRATE_USER') == 4, actions
            assert all(event['actor'] == 'local-migration' for event in before['policy_events']
                       if event['action'].startswith('MIGRATE_')), before['policy_events']
            schema = [line for line in log.splitlines()
                      if 'action=SCHEMA_CHANGE' in line and 'create-index:recovery_probe' in line
                      and 'outcome=COMMITTED' in line]
            assert len(schema) == 1 and '[neo4j:neo4j]' in schema[0], schema
            links = {(row['user'], row['provider'], (row['auth'] or {}).get('id'))
                     for row in before['snapshot']['auth'] if row['provider'] != 'native'}
            assert links == LINKS, links
            return (f"{len(before['policy_events'])} policy events and the schema change in security.log, "
                    f"enforcement as planned (JavaScript driver {before['driver']})")
        if not probes.run('origin-enforcement', observe_origin):
            return probes.failures
        origin.stop()
        if not probes.run('offline-backup', lambda: 'backup contains ' + ', '.join(origin.dump())):
            return probes.failures
        target = Installation(form, image, docker_args=('--env', f'NEO4J_AUTH=neo4j/{BOOTSTRAP_PASSWORD}'))
        if form != 'docker':
            # The fresh installation's own bootstrap password, set the documented way before its first start.
            target.admin_tool('dbms', 'set-initial-password', BOOTSTRAP_PASSWORD)

        def restore():
            target.load(origin.backup)
            target.start()
            return 'loaded into a fresh installation with its own bootstrap password and started'
        if not probes.run('restore-fresh-installation', restore):
            return probes.failures
        probes.run('restored-credentials-kept', lambda: bootstrap_ignored(target))

        def restored_state():
            after = snapshot(target)
            different = [key for key in SNAPSHOT if after[key] != before['snapshot'][key]]
            assert not different, {key: (before['snapshot'][key], after[key]) for key in different}
            record['restored'] = {k: len(v) for k, v in after.items()}
            # The neo4j database was created by the origin's first start, so it has the line's default store format
            # (block from Neo4j 2026.11): the offline dump and load above carried a database of that format.
            stores = admin(target, ('system', "SHOW DATABASES YIELD name, store WHERE name = 'neo4j' RETURN store"))[0]
            store = stores[0]['store'] if stores else None
            problem = smoke.store_format_problem(
                'neo4j', store, release_line.load_manifest(release_line.MANIFEST).neo4j_tag)
            assert problem is None, problem
            record['restored_store'] = store
            return ('users, auth provider links (SHOW USERS WITH AUTH), roles, privileges, graph and index '
                    f'identical; neo4j restored as {store}')
        probes.run('restored-policy', restored_state)

        def restored_enforcement():
            observed, _ = enforcement(target)
            assert observed == before['enforcement'], (before['enforcement'], observed)
            return 'every account observes the same rows and denials as before the backup'
        probes.run('restored-enforcement', restored_enforcement)

        def logged_after_restore():
            # Nothing is replayed into the restored server's log, and its next policy change is written there
            # once, with the restored policy's revision continued.
            assert not policy_events(target.security_log()), 'the restored server logged policy events at start'
            admin(target, ('system', 'CREATE ROLE restoreprobe'))
            log = target.security_log()
            assert '[neo4j]: CREATE ROLE restoreprobe' in log, 'the command is not in security.log'
            events = policy_events(log)
            assert len(events) == 1 and 'CREATE_ROLE' in events[0]['action'] and events[0]['actor'] == 'neo4j', events
            last = max(event['revision'] for event in before['policy_events'])
            assert events[0]['revision'] == last + 1, (events, last)
            admin(target, ('system', 'DROP ROLE restoreprobe'))
            # The policy changes in security.log as evidence: revision, action, actor and outcome only (no values).
            record.setdefault('restored_audit', {})[form] = {
                'origin': [{key: event[key] for key in ('revision', 'action', 'actor', 'outcome')}
                           for event in before['policy_events']],
                'restored': [{key: event[key] for key in ('revision', 'action', 'actor', 'outcome')}
                             for event in events]}
            return (f"no replay; the command and its committed change (revision {events[0]['revision']}, after "
                    f"the origin's {last}) written to the restored security.log")
        probes.run('restored-policy-change-logged', logged_after_restore)

        def restarted():
            target.stop()
            target.start()
            observed, _ = enforcement(target)
            assert observed == before['enforcement'], (before['enforcement'], observed)
            return 'enforcement unchanged after a further restart'
        probes.run('restart-after-restore', restarted)
        target.close()
        target = None

    except Exception as error:
        probes.failures.append(form + ' recovery lifecycle')
        print('FAIL', form, 'recovery lifecycle:', error, flush=True)
    finally:
        for installation in (target, origin):
            if installation:
                installation.close()
    return probes.failures


def policy_events(log):
    """The committed policy changes in a security log, in the order written: revision, action, actor, outcome."""
    events = []
    for line in log.splitlines():
        match = re.search(r'\[([^\]]*)\]: action=(\S+) eventId=\S+ policyRevision=(-?\d+) outcome=(\S+) targets=',
                          line)
        if match:
            events.append({'actor': match.group(1), 'action': match.group(2), 'revision': int(match.group(3)),
                           'outcome': match.group(4)})
    return events


def bootstrap_ignored(server):
    """The restored credentials stand: the fresh installation's own bootstrap password is refused."""
    rejected = http(server, [('system', 'SHOW CURRENT USER YIELD user RETURN user')], password=BOOTSTRAP_PASSWORD)
    assert rejected == [{'error': UNAUTHORIZED}], rejected
    accepted = http(server, [('system', 'SHOW CURRENT USER YIELD user RETURN user')])
    assert accepted == [{'rows': [{'user': 'neo4j'}]}], accepted
    return 'bootstrap password refused, restored administrator password accepted'


class Container:
    """A container of the image started with explicit arguments, for the packaging probes."""

    def __init__(self, image, args, password=smoke.PASSWORD, command=()):
        self.image, self.args, self.password, self.command = image, list(args), password, list(command)
        self.name = 'dozer-recovery-' + uuid.uuid4().hex[:10]
        CONTAINERS.add(self.name)
        # The host port Docker assigns to the container's 7474, read back on first use after each (re)start.
        self.http = None
        self.started = False

    @property
    def url(self):
        if self.http is None:
            self.http = host_ports.published(self.name, 7474)
        return f'http://127.0.0.1:{self.http}'

    def run(self, wait=True):
        # A run that fails can still have created the container: remove() removes it either way.
        self.started = True
        docker('run', '--detach', '--name', self.name, *host_ports.publish(7474),
               '--env', 'NEO4J_server_memory_heap_max__size=512m', '--env', 'NEO4J_server_memory_pagecache_size=128m',
               *self.args, self.image, *self.command)
        if wait:
            self.wait()
        return self

    def wait(self):
        deadline = wait_limit.deadline(at_least=150)
        while time.monotonic() < deadline:
            try:
                answer = http(self, [('neo4j', 'RETURN 1 AS one')], password=self.password)
                if answer[0].get('rows') == [{'one': 1}]:
                    return
            except (OSError, host_ports.NotRunning):  # not listening yet, or exited: the state below tells
                pass
            state = docker('inspect', '--format', '{{.State.Running}}', self.name).stdout.strip()
            if state != 'true':
                raise AssertionError('container exited: ' + self.logs()[-1500:])
            time.sleep(1)
        raise AssertionError('container did not become ready: ' + self.logs()[-1500:])

    def restart(self):
        """Restart the container with docker restart and wait until it answers again."""
        docker('restart', '--timeout', grace(45), self.name, timeout=2 * wait_limit.seconds(at_least=60))
        self.http = None  # Docker may assign another host port at a restart
        self.wait()

    def exited(self, timeout=None):
        """Wait for the container to exit, at most timeout seconds (the wait limit by default), and return its exit
        code."""
        result = docker('wait', self.name, timeout=timeout or wait_limit.seconds(at_least=120))
        return int(result.stdout.strip())

    def logs(self):
        return subprocess.run(['docker', 'logs', self.name], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                              text=True).stdout

    def exec(self, *command, user=None):
        return docker('exec', *(['--user', user] if user else []), self.name, *command, check=False)

    def remove(self):
        if self.started:
            track_volumes(self.name)
            docker('rm', '--force', '--volumes', self.name, check=False)


def owner_of(user):
    """The numeric user ID the server runs as: that of a --user argument, or 7474 (neo4j) started as root."""
    return user.split(':')[0] if user else '7474'


def password_nowhere(container, conf):
    """No file of the configuration the server reads holds the administrator's password (read as root)."""
    found = container.exec('grep', '-rlF', '--', smoke.PASSWORD, conf, user='0').stdout.split()
    assert not found, f'the password is in {found}'
    return 'the password in no configuration file'


def new_volume():
    """A named volume of this run, listed with the run's other volumes at the end."""
    name = 'dozer-recovery-' + uuid.uuid4().hex[:10]
    docker('volume', 'create', name)
    VOLUMES.add(name)
    return name


def image_shell(image, script, user=None):
    return docker('run', '--rm', *(['--user', user] if user else []), '--entrypoint', 'sh', image, '-c', script,
                  check=False)


def server_config_dir(container):
    """The configuration directory the running server was started with (its --config-dir argument)."""
    line = container.exec('sh', '-c', 'tr "\\0" "\\n" < /proc/$(pgrep -x java | head -1)/cmdline '
                                      '| grep -- --config-dir').stdout.strip()
    return line.split('=', 1)[1] if line else ''


def metrics_dir(container):
    """The CSV metrics directory the entrypoint wrote into the running server's configuration."""
    setting = container.exec('grep', '^server.directories.metrics=',
                             f'{server_config_dir(container)}/neo4j.conf').stdout.strip()
    return setting.split('=', 1)[-1]


def host_state(folder):
    """Mode, owner and content of everything under a host folder, to show that a container left it unchanged."""
    return {str(p.relative_to(folder)): (oct(p.stat().st_mode), p.stat().st_uid, p.read_bytes() if p.is_file() else None)
            for p in sorted(folder.rglob('*'))}


def private_directories(container, uid):
    """The directories directly under /tmp that belong to the given user ID, apart from the HTTP server's own work
    directory."""
    found = container.exec('find', '/tmp', '-mindepth', '1', '-maxdepth', '1', '-type', 'd', '-user', str(uid),
                           '!', '-name', 'jetty-*', user='0')
    return sorted(found.stdout.split())


def image_filesystem(image):
    """Nothing world-writable (apart from the sticky temporary directories) and no set-ID file in the image."""
    writable = image_shell(image, 'find / -xdev \\( -path /proc -o -path /sys -o -path /dev \\) -prune -o '
                                  '-perm -o+w ! -type l -print | grep -v -x -e /tmp -e /var/tmp -e /run/lock')
    set_id = image_shell(image, 'find / -xdev -type f -perm /6000 -print')
    problems = writable.stdout.split() + set_id.stdout.split()
    assert not problems, f'world-writable or set-ID files: {problems[:20]}'
    return 'no world-writable path and no set-user-ID or set-group-ID file'


def image_tools(image):
    present = image_shell(image, 'for tool in gcc cc make git curl; do command -v $tool; done').stdout.split()
    assert not present, f'build tools left in the image: {present}'
    return 'no compiler, make, git or curl'


def product_read_only(image):
    """Neither the server's user nor an arbitrary user in the root group can change the product."""
    paths = ['/var/lib/neo4j/lib', '/var/lib/neo4j/bin', '/var/lib/neo4j/plugins', '/var/lib/neo4j/labs',
             '/var/lib/neo4j/web', '/var/lib/neo4j/conf', '/var/lib/neo4j/lib/' + f'dozerdb-core-{smoke.VERSION}.jar']
    script = '; '.join(f'test -w {path} && echo {path}' for path in paths) + '; true'
    writable = image_shell(image, script, user='7474:7474').stdout.split() + \
        image_shell(image, script, user='12345:0').stdout.split()
    assert not writable, f'product writable by the server: {writable}'
    return 'lib, bin, plugins, labs, web and conf read-only for neo4j and for an arbitrary user in the root group'


def root_mode(image, work):
    """The default start (root dropping to neo4j) with the password from a secret file."""
    secret = work / 'neo4j-auth'
    secret.write_text(f'neo4j/{smoke.PASSWORD}')
    secret.chmod(0o644)
    container = Container(image, ['--volume', f'{secret}:/run/secrets/neo4j-auth:ro',
                                  '--env', 'NEO4J_AUTH_FILE=/run/secrets/neo4j-auth'])
    try:
        container.run()
        listing = container.exec('sh', '-c', 'stat -c "%a %U %n" /data /logs /metrics /var/lib/neo4j/conf '
                                             '/var/lib/neo4j/conf/neo4j.conf').stdout
        other = [line for line in listing.splitlines() if line.split()[0][-1] != '0']
        assert len(listing.splitlines()) == 5 and not other, f'accessible to other users: {listing}'
        # Neo4j's umask by default: what the server creates is readable on the host (the folders above keep other
        # users of the container out).
        umask = server_umask(container)
        created = container.exec('stat', '-c', '%a', '/logs/debug.log', '/data/dbms/auth.ini').stdout.split()
        assert umask == '0022' and created == ['644', '644'], (umask, created)
        environment = container.exec('sh', '-c', 'tr "\\0" "\\n" < /proc/$(pgrep -x java | head -1)/environ',
                                     user='neo4j')
        assert environment.returncode == 0, environment.stderr
        leaked = [line.split('=', 1)[0] for line in environment.stdout.splitlines()
                  if line.startswith(('NEO4J_AUTH=', 'NEO4J_AUTH_PATH=')) or smoke.PASSWORD in line]
        assert not leaked, f'secret input in the server environment: {leaked}'
        server_user = container.exec('sh', '-c', 'ps -o user= -p $(pgrep -x java | head -1)').stdout.strip()
        assert server_user == 'neo4j', server_user
        write = container.exec('touch', '/var/lib/neo4j/plugins/injected.jar', user='neo4j')
        assert write.returncode != 0, 'the server user could add a plugin'
        return ('server runs as neo4j; /data, /logs, /metrics and conf closed to other users; server umask 0022, '
                'debug.log and auth.ini 644; no secret input in the server environment; plugins read-only')
    finally:
        container.remove()


def user_mode(image, user, prepare=None, paths=('/data', '/logs', '/metrics'), expect=None, args=()):
    """A non-root user ID starts the server and authenticates; with prepare, the paths are volumes that user owns.
    expect, when given, checks the running container further and describes what it found; args are added to the
    container's arguments."""
    volumes = []
    try:
        if prepare:
            for path in paths:
                name = new_volume()
                volumes.append(name)
                # nocopy keeps Docker from copying the image's folder (and its owner) into the empty volume at every
                # mount, so the volumes behave like folders of the host that the user owns.
                docker('run', '--rm', '--volume', f'{name}:{path}:nocopy', '--entrypoint', 'chown', image, prepare, path)
        mounts = [arg for name, path in zip(volumes, paths)
                  for arg in ('--volume', f'{name}:{path}:nocopy')]
        container = Container(image, ['--user', user, *mounts, '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}', *args])
        try:
            container.run()
            conf = server_config_dir(container)
            mode = container.exec('stat', '-c', '%a', conf).stdout.strip() if conf else ''
            assert conf and conf != '/var/lib/neo4j/conf' and mode == '700', (conf, mode)
            assert f'reads its configuration from {conf}' in container.logs(), 'private configuration not logged'
            private = conf_files_private(container, conf, owner_of(user))
            further = f'; {expect(container)}' if expect else ''
            return (f'started and authenticated as {user}; private configuration {conf} (mode {mode}, logged, '
                    f'{private}){further}')
        finally:
            container.remove()
    finally:
        for name in volumes:
            docker('volume', 'rm', name, check=False)


def user_refused(image):
    """A user ID that can neither write the image's directories nor has mounts of its own is refused explicitly."""
    container = Container(image, ['--user', '12345:12345', '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}'])
    try:
        container.run(wait=False)
        code = container.exited()
        logs = container.logs()
        assert code != 0, 'started without a writable data folder'
        assert 'is not accessible for user: 12345' in logs and '--group-add 0' in logs, logs[-1500:]
        return f'refused (exit {code}) with the permissions advice'
    finally:
        container.remove()


def plugins_refused(image):
    container = Container(image, ['--user', '12345:0', '--env', 'NEO4J_PLUGINS=["apoc"]',
                                  '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}'])
    try:
        container.run(wait=False)
        code = container.exited()
        logs = container.logs()
        assert code != 0 and 'NEO4J_PLUGINS needs a plugins folder' in logs, (code, logs[-1500:])
        return f'refused (exit {code}): plugins are installed by root or into a writable /plugins mount only'
    finally:
        container.remove()


def bootstrap_rotation(image):
    """NEO4J_AUTH with /true requires the administrator to change the initial password before anything else; the change
    is written to the security log, attributed to that administrator."""
    container = Container(image, ['--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}/true'], password=None)
    try:
        container.run(wait=False)
        deadline = wait_limit.deadline(at_least=150)
        while True:
            try:
                first = http(container, [('neo4j', 'RETURN 1 AS one')])
                break
            except OSError:
                assert time.monotonic() < deadline, 'server did not answer: ' + container.logs()[-1500:]
                time.sleep(1)
        assert first == [{'error': 'Neo.ClientError.Security.CredentialsExpired'}], first
        rotated = 'Rotated-admin-pass'
        change = http(container, [('system', f"ALTER CURRENT USER SET PASSWORD FROM '{smoke.PASSWORD}' TO '{rotated}'")])
        assert change == [{'rows': []}], change
        old = http(container, [('neo4j', 'RETURN 1 AS one')])
        assert old == [{'error': UNAUTHORIZED}], old
        accepted = http(container, [('system', 'SHOW CURRENT USER YIELD user RETURN user')], password=rotated)
        assert accepted == [{'rows': [{'user': 'neo4j'}]}], accepted
        log = container.exec('cat', '/logs/security.log').stdout
        rows = policy_events(log)
        assert any(row['actor'] == 'neo4j' and row['outcome'] == 'COMMITTED' and 'PASSWORD' in row['action']
                   for row in rows), rows
        assert "[neo4j]: ALTER CURRENT USER SET PASSWORD FROM '******' TO '******'" in log, 'command not logged'
        assert smoke.PASSWORD not in log and rotated not in log, 'a password is in security.log'
        return ('initial password must change first; old password refused; change and command in security.log, '
                'attributed to neo4j, without either password')
    finally:
        container.remove()


def hardened_auth_off(image):
    container = Container(image, ['--env', 'NEO4J_AUTH=none', '--env', 'NEO4J_dbms_security_hardened=true'])
    try:
        container.run(wait=False)
        code = container.exited()
        logs = container.logs()
        assert code != 0 and 'dbms.security.auth_enabled=true' in logs, (code, logs[-1500:])
        return f'refused (exit {code}): the hardened profile requires authentication'
    finally:
        container.remove()


def metrics_private(container):
    """Without a writable /metrics mount the CSV exporter writes to a private directory, and the log says so."""
    logs = container.logs()
    assert 'is not writable for user' in logs and 'not a mounted folder' in logs, logs[-1500:]
    directory = metrics_dir(container)
    mode = container.exec('stat', '-c', '%a', directory).stdout.strip()
    assert directory.startswith('/tmp/') and mode == '700', (directory, mode)
    return f'metrics in the private directory {directory} (mode {mode}) with a warning'


def restart_read_only_ssl(image, work):
    """Root mode with certificates mounted read-only at /ssl survives a restart of the same container, and the
    entrypoint never changes the mounted files."""
    ssl = work / ('ssl-' + uuid.uuid4().hex[:6])
    (ssl / 'bolt' / 'trusted').mkdir(parents=True)
    (ssl / 'bolt' / 'public.crt').write_text('placeholder certificate\n')
    for path in (ssl, ssl / 'bolt', ssl / 'bolt' / 'trusted'):
        path.chmod(0o755)
    (ssl / 'bolt' / 'public.crt').chmod(0o644)
    before = host_state(ssl)
    container = Container(image, ['--volume', f'{ssl}:/ssl:ro', '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}'])
    try:
        container.run()
        container.restart()
        link = container.exec('readlink', '/var/lib/neo4j/certificates').stdout.strip()
        after = host_state(ssl)
        assert after == before, (before, after)
        assert link == '/ssl', link
        return 'restarted with /ssl read-only; certificates still point at /ssl; host files and modes unchanged'
    finally:
        container.remove()


MIN_PASSWORD_LENGTH = 12  # set only in a NEO4J_CONF folder; the default is 8


def conf_folder(work, text):
    """A host folder holding one neo4j.conf, readable by every user like a typical configuration folder."""
    conf = work / ('conf-' + uuid.uuid4().hex[:6])
    conf.mkdir()
    conf.chmod(0o755)
    (conf / 'neo4j.conf').write_text(text)
    (conf / 'neo4j.conf').chmod(0o644)
    return conf


def short_password_refused(container):
    """The minimum password length of the NEO4J_CONF folder is in force: a password one character shorter than
    MIN_PASSWORD_LENGTH is refused and one of that length accepted."""
    user = 'len' + uuid.uuid4().hex[:6]
    too_short, long_enough = 'x' * (MIN_PASSWORD_LENGTH - 1), 'y' * MIN_PASSWORD_LENGTH
    short = http(container, [('system', f"CREATE USER {user} SET PASSWORD '{too_short}' CHANGE NOT REQUIRED")])
    assert 'error' in short[0], f'a password of {len(too_short)} characters was accepted: {short}'
    longer = http(container, [('system', f"CREATE USER {user} SET PASSWORD '{long_enough}' CHANGE NOT REQUIRED")])
    assert longer == [{'rows': []}], longer
    http(container, [('system', f'DROP USER {user}')])
    return short[0]['error']


def conf_variable_read_only(image, work):
    """A container NEO4J_CONF names a read-only configuration source, as with Neo4j's image: a setting given only there
    takes effect, the environment's settings are added to the server's private copy, and the folder is never changed,
    neither at the first start nor after a restart."""
    conf = conf_folder(work, f'dbms.security.auth_minimum_password_length={MIN_PASSWORD_LENGTH}\n')
    before = host_state(conf)
    container = Container(image, ['--volume', f'{conf}:/config:ro', '--env', 'NEO4J_CONF=/config',
                                  '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}'])
    try:
        container.run()
        refused = short_password_refused(container)
        used = server_config_dir(container)
        assert used and used != '/config', used
        private = conf_files_private(container)
        assert host_state(conf) == before, 'NEO4J_CONF folder changed by the start'
        container.restart()
        short_password_refused(container)
        assert host_state(conf) == before, 'NEO4J_CONF folder changed by the restart'
        return (f'setting from NEO4J_CONF in force ({refused}) at start and after a restart; server reads the copy '
                f'{used} ({private}); the folder unchanged')
    finally:
        container.remove()


def conf_variable_hardened(image, work):
    """The hardened profile given only in a NEO4J_CONF folder is enforced for a non-root user: authentication off is
    refused instead of silently starting without the configuration."""
    conf = conf_folder(work, 'dbms.security.hardened=true\n')
    before = host_state(conf)
    container = Container(image, ['--user', '7474:7474', '--volume', f'{conf}:/config:ro', '--env', 'NEO4J_CONF=/config',
                                  '--env', 'NEO4J_AUTH=none'])
    try:
        container.run(wait=False)
        try:
            code = container.exited(timeout=wait_limit.seconds(at_least=90))
        except subprocess.TimeoutExpired:
            raise AssertionError(f'still running after {wait_limit.seconds(at_least=90):g} s: the hardened profile '
                                 'of NEO4J_CONF was not applied; '
                                 + container.logs()[-800:]) from None
        logs = container.logs()
        assert code != 0 and 'dbms.security.auth_enabled=true' in logs, (code, logs[-1500:])
        assert host_state(conf) == before, 'NEO4J_CONF folder changed'
        return f'refused (exit {code}): hardened profile from NEO4J_CONF enforced; the folder unchanged'
    finally:
        container.remove()


def conf_files_private(container, conf='/var/lib/neo4j/conf', owner='7474'):
    """Every entry of the configuration the server reads admits no other user. The private copy of a server started
    with --user belongs to that user ID, files with mode 600 and folders with mode 700. The configuration of a root
    start (/var/lib/neo4j/conf) belongs to root, and the server's group reads it: files 640 and folders 750 of
    root:neo4j, the folder itself included, so the server cannot change the configuration of its next start."""
    if conf == '/var/lib/neo4j/conf':
        listing = container.exec('find', conf, '-printf', '%m %U %G %y %p\\n', user='0').stdout
        loose = [line for line in listing.splitlines() if not line.startswith(('640 0 7474 f ', '750 0 7474 d '))]
        assert listing and not loose, f'configuration not root:neo4j 640/750: {loose}'
        return f'files 640 and folders 750 of root:neo4j, {len(listing.splitlines())} in all'
    listing = container.exec('find', conf, '-mindepth', '1', '-printf', '%m %U %y %p\\n').stdout
    loose = [line for line in listing.splitlines() if not line.startswith((f'600 {owner} f ', f'700 {owner} d '))]
    assert listing and not loose, f'configuration not private to {owner}: {loose}'
    return f'files 600 and folders 700 of {owner}, {len(listing.splitlines())} in all'


def refused_start(image, args, *expected):
    """The container stops at startup with a non-zero exit and a log naming every expected text."""
    container = Container(image, args)
    try:
        container.run(wait=False)
        try:
            code = container.exited(timeout=wait_limit.seconds(at_least=90))
        except subprocess.TimeoutExpired:
            raise AssertionError(f'still running after {wait_limit.seconds(at_least=90):g} s '
                                 'instead of refusing to start; '
                                 + container.logs()[-800:]) from None
        logs = container.logs()
        missing = [text for text in expected if text not in logs]
        assert code != 0 and not missing, (code, missing, logs[-1500:])
        return code
    finally:
        container.remove()


def root_volume(image, script):
    """A named volume prepared by a root shell of the image with the volume at /config, for files the host cannot
    give to root."""
    name = new_volume()
    docker('run', '--rm', '--volume', f'{name}:/config', '--entrypoint', 'sh', image, '-c', script)
    return name


def conf_unreadable_refused(image, mount):
    """Under --user, a configuration file that user cannot read stops the start instead of being left out, for a
    NEO4J_CONF folder and for a mounted /conf."""
    volume = root_volume(image, 'echo dbms.security.hardened=true > /config/neo4j.conf; chmod 600 /config/neo4j.conf')
    try:
        variable = ['--env', 'NEO4J_CONF=/config'] if mount == '/config' else []
        code = refused_start(image, ['--user', '7474:7474', '--volume', f'{volume}:{mount}:ro', *variable,
                                     '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}'],
                             f'{mount}/neo4j.conf', 'the start is stopped')
        return f'refused (exit {code}): {mount}/neo4j.conf, owned by root with mode 600, named in the log'
    finally:
        docker('volume', 'rm', volume, check=False)


def conf_variable_links_followed(image, work):
    """A NEO4J_CONF folder laid out as a Kubernetes ConfigMap or secret mount works: a top-level symbolic link is
    copied as the file it names (here outside the folder), files linked into a hidden folder are copied once, and
    the hidden folders themselves are skipped."""
    conf = work / ('conf-' + uuid.uuid4().hex[:6])
    revision = conf / '..2026_11_14_00_00_00.000000001'
    revision.mkdir(parents=True)
    (revision / 'apoc.conf').write_text('apoc.export.file.enabled=false\n')
    (conf / '..data').symlink_to(revision.name)
    (conf / 'apoc.conf').symlink_to('..data/apoc.conf')
    (conf / 'neo4j.conf').symlink_to('/run/secrets/dozerdb-neo4j.conf')
    target = conf_folder(work, f'dbms.security.auth_minimum_password_length={MIN_PASSWORD_LENGTH}\n') / 'neo4j.conf'
    for path in (conf, revision):
        path.chmod(0o755)
    (revision / 'apoc.conf').chmod(0o644)
    container = Container(image, ['--volume', f'{conf}:/config:ro',
                                  '--volume', f'{target}:/run/secrets/dozerdb-neo4j.conf:ro',
                                  '--env', 'NEO4J_CONF=/config', '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}'])
    try:
        container.run()
        refused = short_password_refused(container)
        names = sorted(container.exec('ls', '-A', '/var/lib/neo4j/conf').stdout.split())
        apoc = container.exec('cat', '/var/lib/neo4j/conf/apoc.conf').stdout
        assert 'apoc.export.file.enabled=false' in apoc and not [n for n in names if n.startswith('..')], (names, apoc)
        private = conf_files_private(container)
        return (f'linked neo4j.conf in force ({refused}); apoc.conf copied through ..data; hidden folders skipped; '
                f'{private}')
    finally:
        container.remove()


def conf_variable_entry_refused(image, script, args, *expected):
    """A NEO4J_CONF folder, prepared in a volume by a root shell, with an entry the server cannot read as Neo4j's
    server would, stops the start with the entry named in the log instead of starting without it."""
    volume = root_volume(image, script)
    try:
        code = refused_start(image, [*args, '--volume', f'{volume}:/config:ro', '--env', 'NEO4J_CONF=/config',
                                     '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}'], *expected, 'the start is stopped')
        return f'refused (exit {code}): "{expected[0]}" in the log'
    finally:
        docker('volume', 'rm', volume, check=False)


HELM_REVISION = '..2026_11_15_00_00_00.000000001'
HELM_ENV = ['--env', 'NEO4J_CONF=/config/', '--env', 'EXTENDED_CONF=yes']  # as the chart's environment sets them
MAX_FAILED_ATTEMPTS = '7'  # set only as a NEO4J_* variable in the Helm-shaped probes; the default is 3


def projected(folder, files):
    """A folder laid out as Kubernetes mounts a ConfigMap or secret: the files in a hidden revision folder, a ..data
    link to that folder, and one top-level link per file through ..data."""
    revision = folder / HELM_REVISION
    revision.mkdir(parents=True)
    for name, content in files.items():
        (revision / name).write_bytes(content.encode() if isinstance(content, str) else content)
        (revision / name).chmod(0o644)
        (folder / name).symlink_to(f'..data/{name}')
    (folder / '..data').symlink_to(HELM_REVISION)
    for path in (folder, revision):
        path.chmod(0o755)


def helm_config(image, work, settings):
    """A NEO4J_CONF folder laid out as Neo4j's Helm chart mounts /config/: neo4j.conf a directory of one file per
    setting (the image's JVM arguments in one server.jvm.additional file, as the chart writes them, and the given
    settings), the logging configurations in server-logs.xml/ and user-logs.xml/ directories that the settings name,
    and the initial password in a neo4j-auth/ secret."""
    config = work / ('helm-' + uuid.uuid4().hex[:6])
    config.mkdir()
    config.chmod(0o755)
    defaults = container_file(image, '/var/lib/neo4j/conf/neo4j.conf').decode()
    jvm = [line.split('=', 1)[1] for line in defaults.splitlines() if line.startswith('server.jvm.additional=')]
    projected(config / 'neo4j.conf', {
        'server.default_listen_address': '0.0.0.0',
        'server.jvm.additional': '\n'.join(jvm),
        'server.logs.config': '/config/server-logs.xml/server-logs.xml',
        'server.logs.user.config': '/config/user-logs.xml/user-logs.xml',
        'dbms.security.auth_minimum_password_length': str(MIN_PASSWORD_LENGTH),
        **settings})
    for name in ('server-logs.xml', 'user-logs.xml'):
        projected(config / name, {name: container_file(image, f'/var/lib/neo4j/conf/{name}')})
    projected(config / 'neo4j-auth', {'NEO4J_AUTH': f'neo4j/{smoke.PASSWORD}'})
    return config


def settings_in_force(container, expected):
    """The running server's values of the expected settings, as SHOW SETTINGS gives them, are the expected ones."""
    names = ', '.join(f"'{name}'" for name in expected)
    rows = admin(container, ('system', f'SHOW SETTINGS YIELD name, value WHERE name IN [{names}] '
                                       'RETURN name, value'))[0]
    found = {row['name']: row['value'] for row in rows}
    assert found == expected, (found, expected)


def volume_from(image, folder, script):
    """A named volume holding a copy of a host folder (symbolic links kept as links), then changed by a root shell
    script run with the volume at /config."""
    name = new_volume()
    docker('run', '--rm', '--volume', f'{folder}:/source:ro', '--volume', f'{name}:/config', '--entrypoint', 'sh',
           image, '-c', f'cp -a /source/. /config && {script}')
    return name


def volume_state(image, name):
    """Mode, owners, link target and content digest of everything in a volume, to show a container left it unchanged."""
    return docker('run', '--rm', '--volume', f'{name}:/config:ro', '--entrypoint', 'sh', image, '-c',
                  "find /config -printf '%m %U %G %y %p %l\\n' | sort; "
                  'find /config -type f -exec sha256sum {} + | sort').stdout


GROUP_ONLY = 'chown -R root:7474 /config && find /config -type f -exec chmod 0440 {} + && ' \
             'find /config -type d -exec chmod 0755 {} +'  # as Kubernetes projects files with fsGroup 7474


def helm_layout(image, work, user=None, group_only=False):
    """Neo4j's Helm chart form: NEO4J_CONF=/config/ names a folder whose neo4j.conf is a directory of one file per
    setting, each part laid out as a ConfigMap or secret mount, and the initial password comes from NEO4J_AUTH_PATH.
    A setting given only in the directory, a NEO4J_* variable and a setting the entrypoint derives (the metrics
    directory) are all in force; the copy keeps the directory form, every entry private to the server's user; the
    folder is unchanged; a restart works. The hardened profile, from the directory or from a variable, still refuses
    authentication off. With group_only the folder is a volume whose files belong to root and group 7474 with mode
    0440, so the server's user can read them through its group only."""
    user_args = ['--user', user] if user else []
    owner = owner_of(user)
    volumes = []

    def source(settings):
        """The mount argument of a Helm-shaped folder with the given settings, and a function giving its state."""
        config = helm_config(image, work, settings)
        if not group_only:
            return f'{config}:/config:ro', lambda: host_state(config)
        volumes.append(volume_from(image, config, GROUP_ONLY))
        return f'{volumes[-1]}:/config:ro', lambda volume=volumes[-1]: volume_state(image, volume)

    expected = {'dbms.security.auth_minimum_password_length': str(MIN_PASSWORD_LENGTH),
                'dbms.security.auth_max_failed_attempts': MAX_FAILED_ATTEMPTS,
                'server.directories.metrics': '/metrics',
                'server.logs.config': '/config/server-logs.xml/server-logs.xml'}
    try:
        mount, state = source({})
        before = state()
        variable = f'NEO4J_dbms_security_auth__max__failed__attempts={MAX_FAILED_ATTEMPTS}'
        container = Container(image, [*user_args, '--volume', mount, *HELM_ENV,
                                      '--env', 'NEO4J_AUTH_PATH=/config/neo4j-auth/NEO4J_AUTH', '--env', variable])
        try:
            container.run()
            refused = short_password_refused(container)
            settings_in_force(container, expected)
            conf = server_config_dir(container)
            written = container.exec('cat', f'{conf}/neo4j.conf/dbms.security.auth_max_failed_attempts').stdout
            assert written == MAX_FAILED_ATTEMPTS, f'the variable as a setting file: {written!r}'
            private = conf_files_private(container, conf, owner)
            secret = password_nowhere(container, conf)
            assert state() == before, 'NEO4J_CONF folder changed by the start'
            container.restart()
            settings_in_force(container, expected)
            assert state() == before, 'NEO4J_CONF folder changed by the restart'
        finally:
            container.remove()
        codes = []
        for settings, variable in (({'dbms.security.hardened': 'true'}, []),
                                   ({}, ['--env', 'NEO4J_dbms_security_hardened=true'])):
            mount, state = source(settings)
            hardened_before = state()
            codes.append(refused_start(image, [*user_args, '--volume', mount, *HELM_ENV, '--env', 'NEO4J_AUTH=none',
                                               *variable], 'dbms.security.auth_enabled=true'))
            assert state() == hardened_before, 'NEO4J_CONF folder changed by a refused start'
    finally:
        for volume in volumes:
            docker('volume', 'rm', volume, check=False)
    form = 'files 0440 of root and group 7474' if group_only else 'host folder'
    return (f'{form}: directory setting ({refused}), variable and derived setting in force at start and after a '
            f'restart; {conf}/neo4j.conf a directory, {private}, {secret}; folder unchanged; hardened profile from '
            f'the directory and from a variable refused authentication off (exits {codes})')


ROOT_ONLY_CANARY = 'root-only-canary-value'


def conf_variable_root_only_refused(image, work):
    """Started as root, the NEO4J_CONF tree is read with the server user's rights, as Neo4j's server reads it: a link
    in it to a file only root can read (mode 600 in a volume mounted elsewhere in the container) stops the start with
    the entry named, and the file's content never reaches the configuration."""
    secret = new_volume()
    conf = work / ('conf-' + uuid.uuid4().hex[:6])
    conf.mkdir()
    conf.chmod(0o755)
    (conf / 'neo4j.conf').symlink_to('/run/root-only/neo4j.conf')
    container = Container(image, ['--volume', f'{conf}:/config:ro', '--volume', f'{secret}:/run/root-only:ro',
                                  '--env', 'NEO4J_CONF=/config', '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}'])
    try:
        docker('run', '--rm', '--volume', f'{secret}:/secret', '--entrypoint', 'sh', image, '-c',
               f'printf "dbms.security.auth_minimum_password_length={MIN_PASSWORD_LENGTH}\\n# {ROOT_ONLY_CANARY}\\n" '
               '> /secret/neo4j.conf && chmod 600 /secret/neo4j.conf && chmod 755 /secret')
        container.run(wait=False)
        try:
            code = container.exited(timeout=wait_limit.seconds(at_least=90))
        except subprocess.TimeoutExpired:
            code = None  # still running: the file was read
        copied = subprocess.run(['docker', 'cp', f'{container.name}:/var/lib/neo4j/conf', '-'],
                                capture_output=True).stdout  # a tar stream of the configuration, as bytes
        leaked = ROOT_ONLY_CANARY.encode() in copied
        named = '/config/neo4j.conf is not readable for user neo4j' in container.logs()
        assert code not in (None, 0) and named and copied and not leaked, \
            (f'exit {code}', f'named {named}', f'content in the configuration {leaked}', container.logs()[-800:])
        return f'refused (exit {code}): /config/neo4j.conf named; the root-only content is not in the configuration'
    finally:
        container.remove()
        docker('volume', 'rm', secret, check=False)


SERVICE_LINKS = {  # what Kubernetes injects for a Service named neo4j (enableServiceLinks defaults to true)
    'NEO4J_SERVICE_HOST': '10.96.0.17', 'NEO4J_SERVICE_PORT': '7687', 'NEO4J_SERVICE_PORT_TCP_BOLT': '7687',
    'NEO4J_PORT': 'tcp://10.96.0.17:7687', 'NEO4J_PORT_7687_TCP': 'tcp://10.96.0.17:7687',
    'NEO4J_PORT_7687_TCP_PROTO': 'tcp', 'NEO4J_PORT_7687_TCP_PORT': '7687', 'NEO4J_PORT_7687_TCP_ADDR': '10.96.0.17'}


def helm_service_links(image, work):
    """The Helm layout as root with the service-link variables Kubernetes injects for a Service named neo4j: they are
    not settings (no lower-case letter in their names), so the server starts and authenticates, each name is logged
    once as skipped, and no value is printed; the NEO4J_* setting variable still takes effect."""
    config = helm_config(image, work, {})
    links = [arg for name, value in SERVICE_LINKS.items() for arg in ('--env', f'{name}={value}')]
    container = Container(image, ['--volume', f'{config}:/config:ro', *HELM_ENV, *links,
                                  '--env', 'NEO4J_AUTH_PATH=/config/neo4j-auth/NEO4J_AUTH',
                                  '--env', f'NEO4J_dbms_security_auth__max__failed__attempts={MAX_FAILED_ATTEMPTS}'])
    try:
        container.run()
        settings_in_force(container, {'dbms.security.auth_max_failed_attempts': MAX_FAILED_ATTEMPTS})
        logs = container.logs()
        counts = {name: logs.count(f'{name} is not a setting') for name in SERVICE_LINKS}
        assert all(count == 1 for count in counts.values()), counts
        assert '10.96.0.17' not in logs, 'a service-link value was printed'
        return f'started with {len(SERVICE_LINKS)} service-link variables, each logged once as not a setting'
    finally:
        container.remove()


def secret_hard_link_left_out(image, variable, private=False):
    """Started as root, the secret file that variable (NEO4J_AUTH_PATH or NEO4J_AUTH_FILE) names and a hard link to it
    in the NEO4J_CONF folder are left out of the copy: they are the same file, whatever their paths. The secret lies in
    the folder; with private, it lies beside the folder in a directory only root can enter, so the copy, which runs as
    the server's user, can match the link only by the identity root recorded."""
    secrets = 'private' if private else 'conf/secrets'
    volume = root_volume(image, f'mkdir -p /config/conf /config/{secrets} && '
                                f'printf %s {shlex.quote("neo4j/" + smoke.PASSWORD)} > /config/{secrets}/auth && '
                                f'chmod 644 /config/{secrets}/auth && '
                                f'ln /config/{secrets}/auth /config/conf/auth-link && '
                                f'echo dbms.security.auth_minimum_password_length={MIN_PASSWORD_LENGTH} '
                                '> /config/conf/neo4j.conf' + (' && chmod 700 /config/private' if private else ''))
    container = Container(image, ['--volume', f'{volume}:/vol:ro', '--env', 'NEO4J_CONF=/vol/conf',
                                  '--env', f'{variable}=/vol/{secrets}/auth'])
    try:
        container.run()
        logs = container.logs()
        expected = ['/vol/conf/auth-link'] + ([] if private else ['/vol/conf/secrets/auth'])
        missing = [path for path in expected if f'The secret file {path} is left out' not in logs]
        assert not missing, f'not logged as left out: {missing}'
        where = 'in a root-only directory beside the folder' if private else 'in the folder'
        return (f'{variable} secret {where} and its hard link left out and logged; '
                f'{password_nowhere(container, "/var/lib/neo4j/conf")}')
    finally:
        container.remove()
        docker('volume', 'rm', volume, check=False)


def secret_unreadable_left_out(image):
    """Started as root, a secret file that NEO4J_AUTH_PATH names inside the NEO4J_CONF folder is left out without being
    checked. The file belongs to the server's user with mode 044: the image's permission test reads it as readable
    (every other user may read it) and root reads the password, but the server's user, its owner, cannot. The check
    pass, which runs as that user and stops the start at an entry it cannot read, skips the files it leaves out, so
    the server starts and the secret is never read or copied."""
    volume = root_volume(image, f'mkdir -p /config/conf/secrets && '
                                f'printf %s {shlex.quote("neo4j/" + smoke.PASSWORD)} > /config/conf/secrets/auth && '
                                'chown 7474:7474 /config/conf/secrets/auth && chmod 044 /config/conf/secrets/auth && '
                                f'echo dbms.security.auth_minimum_password_length={MIN_PASSWORD_LENGTH} '
                                '> /config/conf/neo4j.conf')
    container = Container(image, ['--volume', f'{volume}:/vol:ro', '--env', 'NEO4J_CONF=/vol/conf',
                                  '--env', 'NEO4J_AUTH_PATH=/vol/conf/secrets/auth'])
    try:
        container.run()
        logs = container.logs()
        assert 'The secret file /vol/conf/secrets/auth is left out' in logs, 'the secret was not logged as left out'
        assert 'not readable for user' not in logs, 'the check pass read the left-out secret'
        copied = container.exec('test', '-e', '/var/lib/neo4j/conf/secrets/auth', user='0')
        assert copied.returncode != 0, 'the root-only secret was copied'
        return ('secret its owner, the server\'s user, cannot read (044) left out unchecked and logged; '
                f'{password_nowhere(container, "/var/lib/neo4j/conf")}')
    finally:
        container.remove()
        docker('volume', 'rm', volume, check=False)


def secret_bind_mount_left_out(image, work):
    """Started as root, one host secret file is bind-mounted twice: where NEO4J_AUTH_PATH names it, outside the
    folder, and as a file of the host NEO4J_CONF folder. The two paths differ, yet they are the same file, so the
    folder's copy is left out of the configuration and logged."""
    secret = work / ('bind-auth-' + uuid.uuid4().hex[:6])
    secret.write_text(f'neo4j/{smoke.PASSWORD}')
    secret.chmod(0o644)
    conf = conf_folder(work, f'dbms.security.auth_minimum_password_length={MIN_PASSWORD_LENGTH}\n')
    # The mount point inside the read-only folder; the bind mount hides this empty file.
    (conf / 'auth').write_text('')
    (conf / 'auth').chmod(0o644)
    container = Container(image, ['--volume', f'{conf}:/config:ro', '--volume', f'{secret}:/config/auth:ro',
                                  '--volume', f'{secret}:/run/secrets/neo4j-auth:ro', '--env', 'NEO4J_CONF=/config',
                                  '--env', 'NEO4J_AUTH_PATH=/run/secrets/neo4j-auth'])
    try:
        container.run()
        assert 'The secret file /config/auth is left out' in container.logs(), \
            'the bind-mounted secret in the folder was not logged as left out'
        return ('secret bind-mounted into the folder and at NEO4J_AUTH_PATH matched as one file, left out and logged; '
                f'{password_nowhere(container, "/var/lib/neo4j/conf")}')
    finally:
        container.remove()


def link_loop_refused(image):
    """A symbolic link loop in a NEO4J_CONF folder makes find fail after every entry it lists passes the checks; the
    start is stopped instead of copying an incomplete tree."""
    volume = root_volume(image, 'echo server.memory.pagecache.size=96m > /config/neo4j.conf && mkdir /config/sub && '
                                'ln -s .. /config/sub/loop')
    try:
        code = refused_start(image, ['--volume', f'{volume}:/config:ro', '--env', 'NEO4J_CONF=/config',
                                     '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}'],
                             'File system loop detected', 'could not be read completely', 'the start is stopped')
        return f'refused (exit {code}): the loop reported and the folder named'
    finally:
        docker('volume', 'rm', volume, check=False)


def environ_not_copied(image):
    """Started as root with a plain NEO4J_AUTH, a NEO4J_CONF folder the server's user can write holds a link to
    /proc/self/environ: the copy runs with a clean environment, so the password never reaches the configuration."""
    volume = root_volume(image, f'echo dbms.security.auth_minimum_password_length={MIN_PASSWORD_LENGTH} '
                                '> /config/neo4j.conf && ln -s /proc/self/environ /config/environ && '
                                'chown -R 7474:7474 /config')
    container = Container(image, ['--volume', f'{volume}:/config', '--env', 'NEO4J_CONF=/config',
                                  '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}'])
    try:
        container.run()
        copied = container.exec('cat', '/var/lib/neo4j/conf/environ', user='0')
        assert copied.returncode == 0, 'the environ link was not copied: ' + copied.stderr
        entries = len(copied.stdout.split(chr(0)))
        return f'environ copied with {entries} entries; {password_nowhere(container, "/var/lib/neo4j/conf")}'
    finally:
        container.remove()
        docker('volume', 'rm', volume, check=False)


def conf_variable_overlap_refused(image, work, variable, mount):
    """A NEO4J_CONF that contains the configuration folder the entrypoint writes, or lies inside it, stops the start:
    the copy would recurse into its own destination, or empty its own source."""
    args = ['--env', f'NEO4J_CONF={variable}', '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}']
    if mount:
        folder = conf_folder(work, 'server.memory.pagecache.size=96m\n')
        args = ['--volume', f'{folder}:{mount}:ro', *args]
    code = refused_start(image, args, f'NEO4J_CONF names {variable}', 'the start is stopped')
    return f'refused (exit {code}): NEO4J_CONF={variable} named'


def conf_mount_private(image, work, user=None):
    """A mounted /conf whose files the host user owns with mode 644 is copied with its setting in force, and the copy
    is private to the server's user: /var/lib/neo4j/conf started as root, the private copy under --user."""
    conf = conf_folder(work, f'dbms.security.auth_minimum_password_length={MIN_PASSWORD_LENGTH}\n')
    (conf / 'server-logs.xml').write_bytes(container_file(image, '/var/lib/neo4j/conf/server-logs.xml'))
    (conf / 'server-logs.xml').chmod(0o644)
    container = Container(image, [*(['--user', user] if user else []), '--volume', f'{conf}:/conf:ro',
                                  '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}'])
    try:
        container.run()
        refused = short_password_refused(container)
        private = conf_files_private(container, server_config_dir(container), owner_of(user))
        return f'/conf copied, its setting in force ({refused}); {private}'
    finally:
        container.remove()


def container_file(image, path):
    """The bytes of a file of the image. It calls subprocess directly because docker() decodes its output as text."""
    return subprocess.run(['docker', 'run', '--rm', '--entrypoint', 'cat', image, path], check=True,
                          capture_output=True).stdout


def shared_tmp_kept(image):
    """Two containers of the same user ID that share one /tmp volume keep each other's private configuration: a start
    removes only the private files of its own container."""
    name = new_volume()
    args = ['--user', '7474:7474', '--volume', f'{name}:/tmp', '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}']
    first = Container(image, args)
    second = Container(image, args)
    try:
        first.run()
        kept = server_config_dir(first)
        second.run()
        other = server_config_dir(second)
        present = first.exec('test', '-f', f'{kept}/neo4j.conf').returncode == 0
        assert kept and other and kept != other and present, (kept, other, present)
        first.restart()
        assert second.exec('test', '-f', f'{other}/neo4j.conf').returncode == 0, f'{other} removed by a restart'
        return f'{kept} kept after the second start; {other} kept after a restart of the first container'
    finally:
        first.remove()
        second.remove()
        docker('volume', 'rm', name, check=False)


def private_dirs_after_restart():
    """After a restart, a non-root user's private configuration and metrics directories replace the earlier ones
    instead of piling up, and the value of a _FILE setting is stored in plain text in the private configuration."""
    def check(container):
        uid = container.exec('id', '-u').stdout.strip()
        first = private_directories(container, uid)
        conf = server_config_dir(container)
        stored = container.exec('grep', '-c', '-F', CANARY, f'{conf}/neo4j.conf').stdout.strip()
        assert stored == '1', f'_FILE value not in {conf}/neo4j.conf'
        container.restart()
        conf = server_config_dir(container)
        metrics = metrics_dir(container)
        now = private_directories(container, uid)
        assert now == sorted({conf, metrics}), f'private directories after a restart: {now} (before: {first})'
        assert not set(first) & set(now), (first, now)
        return f'after a restart only {now}; the _FILE value is stored in the private neo4j.conf'
    return check


def hard_link_skipped(image):
    """A hard link to a product file placed in a folder the server owns never hands that file to the server's user at
    the next root start."""
    product = f'/var/lib/neo4j/lib/dozerdb-core-{smoke.VERSION}.jar'
    container = Container(image, ['--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}'])
    try:
        container.run()
        before = container.exec('stat', '-c', '%U:%G %a', product).stdout.strip()
        by_server = container.exec('ln', product, '/var/lib/neo4j/run/linked.jar', user='neo4j')
        how = 'by neo4j'
        if by_server.returncode != 0:
            # The kernel's protected_hardlinks refused it; hosts without that protection allow it, so the link is
            # made as root to give the entrypoint the same situation.
            made = container.exec('ln', product, '/var/lib/neo4j/run/linked.jar', user='0')
            assert made.returncode == 0, made.stderr
            how = 'as root (protected_hardlinks refused neo4j)'
        container.restart()
        after = container.exec('stat', '-c', '%U:%G %a', product).stdout.strip()
        assert after == before, f'product file changed from {before} to {after}'
        assert 'linked.jar' in container.logs(), 'no warning about the hard link'
        return f'link made {how}; after a restart {product} is still {after}, with a warning'
    finally:
        container.remove()


ARGUMENT_PASSWORD = 'Argument-file-pass'


def password_watch(seconds):
    """The watcher of password_argument_file: a shell loop that, every 50 ms for about seconds, prints every command
    line in the container, and in the round where neo4j-admin's set-initial-password runs also lists the files
    under /tmp that hold the password, then exits 0; exit 1 when it never ran."""
    rounds = round(seconds / 0.05)
    return (f'i=0; while [ $i -lt {rounds} ]; do echo RO""UND; found=; for p in /proc/[0-9]*; do '
            'c=$(tr "\\0" " " < $p/cmdline 2>/dev/null); printf "%s\\n" "$c"; '
            'case "$c" in *set-initial-passwor[d]*) found=1;; esac; done; '
            f'if [ -n "$found" ]; then echo FI""LES; grep -rlF -- {ARGUMENT_PASSWORD} /tmp; exit 0; fi; '
            'i=$((i+1)); sleep 0.05; done; exit 1')


def password_argument_file(image):
    """The initial password is never on a command line: neo4j-admin set-initial-password is observed with an @file
    argument. A start killed while that file exists leaves no file with the password after the next start."""
    container = Container(image, ['--env', f'NEO4J_AUTH=neo4j/{ARGUMENT_PASSWORD}'], password=ARGUMENT_PASSWORD)
    try:
        container.run(wait=False)
        # Every 50 ms the watcher prints every command line in the container; in the round where neo4j-admin's
        # set-initial-password is running, it also lists the files under /tmp that hold the password. The pattern [d]
        # and the split markers keep the watcher's own command line, which it prints too, from matching itself.
        seen = container.exec('sh', '-c', password_watch(wait_limit.seconds()), user='0')
        docker('kill', container.name, check=False)
        assert seen.returncode == 0, 'set-initial-password not observed: ' + seen.stderr
        lines = [line for line in seen.stdout.splitlines() if not line.startswith('sh -c i=0;')]  # the watcher
        assert not [line for line in lines if ARGUMENT_PASSWORD in line], 'password on a command line'
        last, files = seen.stdout.rsplit('ROUND', 1)[1].split('FILES', 1)
        admin = [line for line in last.splitlines() if 'set-initial-password' in line and not line.startswith('sh -c')]
        assert admin and all('@/tmp/' in line for line in admin), admin
        assert files.split(), 'the password file was not observed before the kill'
        docker('start', container.name)
        container.wait()
        left = container.exec('grep', '-rlF', '--', ARGUMENT_PASSWORD, '/tmp', user='0').stdout.split()
        assert not left, f'password left in {left} after the next start'
        return (f'{len(admin)} set-initial-password command lines with an @/tmp/ argument and no password; killed '
                'with the file present; none left after the next start')
    finally:
        container.remove()


SPECIAL_PASSWORD = '@Sp ace "dq" \'sq\' back\\slash #hash \u00e9'  # no "/", which NEO4J_AUTH separates on
CANARY = 'secret-file-canary-value'


def secret_setting(work):
    """Container arguments that set a secret setting (the Bolt key password) from a _FILE secret holding CANARY."""
    canary = work / ('canary-' + uuid.uuid4().hex[:6])
    canary.write_text(CANARY)
    canary.chmod(0o644)
    return ['--volume', f'{canary}:/run/secrets/canary:ro',
            '--env', 'NEO4J_dbms_ssl_policy_bolt_private__key__password_FILE=/run/secrets/canary']


def secrets_not_printed(image, work):
    """With NEO4J_DEBUG the entrypoint prints neither the initial password nor a value read from a secret file, the
    command it prints carries @<private file> instead of the password, no file under /tmp holds the password after the
    start, and a password with spaces, quotes, backslashes and @ still works. The _FILE value is stored in plain text
    in the server's private neo4j.conf, as documented."""
    auth = work / ('auth-' + uuid.uuid4().hex[:6])
    auth.write_text(f'neo4j/{SPECIAL_PASSWORD}')
    auth.chmod(0o644)
    container = Container(image, ['--env', 'NEO4J_DEBUG=yes',
                                  '--volume', f'{auth}:/run/secrets/auth:ro', '--env', 'NEO4J_AUTH_FILE=/run/secrets/auth',
                                  *secret_setting(work)],
                          password=SPECIAL_PASSWORD)
    try:
        container.run()
        logs = container.logs()
        printed = [name for name, value in (('password', SPECIAL_PASSWORD), ('password word', 'back\\slash'),
                                            ('secret-file value', CANARY)) if value in logs]
        assert not printed, f'printed under NEO4J_DEBUG: {printed}'
        assert 'set-initial-password @<private file>' in logs, 'debug output without the initial password step'
        left = container.exec('grep', '-rlF', '-e', 'Sp ace', '-e', CANARY, '/tmp', user='0').stdout.split()
        assert not left, f'password or secret-file value under /tmp: {left}'
        stored = container.exec('sh', '-c', f'grep -lF {CANARY} /var/lib/neo4j/conf/*; '
                                            'stat -c "%a %U" /var/lib/neo4j/conf/neo4j.conf').stdout.split()
        assert stored == ['/var/lib/neo4j/conf/neo4j.conf', '640', 'root'], stored
        return ('password with spaces, quotes, backslash and @ accepted; neither it nor a secret-file value printed or '
                'under /tmp; the _FILE value in neo4j.conf (640, root)')
    finally:
        container.remove()


def invalid_auth_redacted(image):
    container = Container(image, ['--env', f'NEO4J_AUTH=neo4j:{CANARY}'])
    try:
        container.run(wait=False)
        code = container.exited()
        logs = container.logs()
        assert code != 0 and 'Invalid value for NEO4J_AUTH' in logs, (code, logs[-1500:])
        assert CANARY not in logs, 'the invalid NEO4J_AUTH value was printed'
        return f'refused (exit {code}) without printing the value'
    finally:
        container.remove()


def server_pid(container):
    """The server's process, by its name: the first process (tini) carries the server's whole command line too."""
    return container.exec('sh', '-c', 'pgrep -x java | head -1').stdout.strip()


def server_umask(container):
    """The umask of the running server process, as the kernel reports it."""
    status = container.exec('sh', '-c', f'grep ^Umask: /proc/{server_pid(container)}/status', user='0').stdout.split()
    return status[-1] if status else ''


def entrypoint_command(image, args, script, user=None):
    """Run a shell script as the image's command: the entrypoint prepares the configuration and the environment as
    for the server, then runs the script as the server's user in the server's place. Returns the finished process,
    its output and errors together."""
    name = 'dozer-recovery-' + uuid.uuid4().hex[:10]
    CONTAINERS.add(name)
    # Not through docker(): the entrypoint's messages (stderr) belong in the same text as the script's output.
    return subprocess.run(['docker', 'run', '--rm', '--name', name, *(['--user', user] if user else []), *args, image,
                           'sh', '-c', script], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                          timeout=wait_limit.seconds(at_least=120))


HARDENED_VARIABLE = ['--env', 'NEO4J_dbms_security_hardened=true']
UMASK_SCRIPT = 'umask; touch /logs/umask-probe && stat -c %a /logs/umask-probe'


def umask_per_profile(image, work):
    """The entrypoint keeps Neo4j's umask (0022) by default, as root and under --user, so what the server writes into
    a mounted folder is readable on the host; with the hardened profile, given as a variable, in a mounted /conf or
    in a NEO4J_CONF directory of one file per setting, it starts the server with umask 0027."""
    conf = conf_folder(work, 'dbms.security.hardened=true\n')
    directory = work / ('conf-' + uuid.uuid4().hex[:6])
    (directory / 'neo4j.conf').mkdir(parents=True)
    (directory / 'neo4j.conf' / 'dbms.security.hardened').write_text('true')
    for path in (directory, directory / 'neo4j.conf'):
        path.chmod(0o755)
    (directory / 'neo4j.conf' / 'dbms.security.hardened').chmod(0o644)
    commented = conf_folder(work, '#dbms.security.hardened=true\ndbms.security.hardened=false\n')
    cases = (('default as root', [], None, ['0022', '644']),
             ('default as 7474', [], '7474:7474', ['0022', '644']),
             ('hardened=false and a commented line in /conf', ['--volume', f'{commented}:/conf:ro'], None, ['0022', '644']),
             ('hardened variable as root', HARDENED_VARIABLE, None, ['0027', '640']),
             ('hardened variable as 7474', HARDENED_VARIABLE, '7474:7474', ['0027', '640']),
             ('a variable value that is not false ("-n")', ['--env', 'NEO4J_dbms_security_hardened=-n'], None,
              ['0027', '640']),
             ('hardened in /conf', ['--volume', f'{conf}:/conf:ro'], None, ['0027', '640']),
             ('hardened in a NEO4J_CONF directory', ['--volume', f'{directory}:/config:ro', '--env', 'NEO4J_CONF=/config'],
              '7474:7474', ['0027', '640']))
    for label, args, user, expected in cases:
        result = entrypoint_command(image, args, UMASK_SCRIPT, user)
        found = result.stdout.split()[-2:]
        assert result.returncode == 0 and found == expected, (label, result.returncode, result.stdout[-800:])
    return '; '.join(f'{label}: umask {expected[0]}, new file {expected[1]}' for label, _, _, expected in cases)


def conf_root_owned(image):
    """Started as root, the configuration the server reads belongs to root, with the server's group reading it
    (750/640): the server's user can read it and can neither change, add, remove nor replace a file of it, before and
    after a restart, and a _FILE password still starts the server."""
    container = Container(image, ['--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}',
                                  '--env', f'NEO4J_dbms_security_auth__minimum__password__length={MIN_PASSWORD_LENGTH}'])
    attempts = ('echo x >> /var/lib/neo4j/conf/neo4j.conf', 'touch /var/lib/neo4j/conf/added.conf',
                'rm /var/lib/neo4j/conf/neo4j.conf', 'mv /var/lib/neo4j/conf/neo4j.conf /var/lib/neo4j/conf/moved',
                'ln -sf /tmp/elsewhere /var/lib/neo4j/conf/neo4j.conf', 'chmod 600 /var/lib/neo4j/conf/neo4j.conf',
                'mv /var/lib/neo4j/conf /var/lib/neo4j/conf-moved')
    try:
        container.run()
        for round_ in ('first start', 'restart'):
            owned = conf_files_private(container)
            read = container.exec('grep', '-c', 'auth_minimum_password_length', '/var/lib/neo4j/conf/neo4j.conf',
                                  user='neo4j')
            assert read.returncode == 0 and read.stdout.strip() == '1', (round_, read.stdout, read.stderr)
            done = [attempt for attempt in attempts
                    if container.exec('sh', '-c', attempt, user='neo4j').returncode == 0]
            assert not done, f'{round_}: the server user could: {done}'
            short_password_refused(container)
            if round_ == 'first start':
                container.restart()
        return f'{owned}; readable and not changeable by neo4j ({len(attempts)} attempts refused) at start and after a restart'
    finally:
        container.remove()


JVM_SECRET = 'jvm-argument-canary-value'
ENVIRONMENT_SCAN = ('tr "\\0" "\\n" < {source} 2>/dev/null | grep -e "^NEO4J_AUTH=" -e "^NEO4J_AUTH_PATH=" '
                    f'-e "{smoke.PASSWORD}" -e "{CANARY}" -e "{JVM_SECRET}" -e "private__key__password" '
                    '-e "^NEO4J_dbms_security_oidc_" -e "^NEO4J_server_jvm_additional="')


def environment_scrubbed(image, user=None):
    """Plain NEO4J_AUTH, a plain secret setting variable and a JVM argument that carries a secret: once the server
    runs, no process of the container holds them in its environment, the container's first process (tini) included,
    as root and under --user; the settings are in force (the password authenticates, the secret setting is in the
    server's configuration). A setting variable that names no secret stays in the server's environment, as with
    Neo4j's image."""
    container = Container(image, [*(['--user', user] if user else []), '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}',
                                  '--env', f'NEO4J_dbms_ssl_policy_bolt_private__key__password={CANARY}',
                                  '--env', f'NEO4J_server_jvm_additional=-Dprobe.password={JVM_SECRET}',
                                  '--env', 'NEO4J_SERVICE_HOST=10.0.0.1'])
    try:
        container.run()
        first = container.exec('cat', '/proc/1/comm').stdout.strip()
        assert first == 'tini', f'the first process is {first}'
        # Each line is "<pid>:<name>" for a secret variable. The scan runs as root and as the server's user, since
        # root in a container may not read the environment of another user's process, and every process must have
        # been read by one of them. The scanning shell is left out: a command run with docker exec starts with the
        # container's environment.
        script = ('for p in /proc/[0-9]*; do [ "$p" = "/proc/$$" ] && continue; '
                  'tr "\\0" "\\n" < $p/environ 2>/dev/null > /tmp/environment-scan.$$ && echo "read:${p#/proc/}"; '
                  + ENVIRONMENT_SCAN.format(source='/tmp/environment-scan.$$') +
                  ' | sed "s/=.*//; s|^|${p#/proc/}:|"; done; '
                  'rm -f /tmp/environment-scan.$$; echo "all:$(ls -d /proc/[0-9]* | wc -l)"')
        found = set()
        for scanner in ('0', owner_of(user)):
            scan = container.exec('sh', '-c', script, user=scanner)
            assert scan.stdout.split()[-1:] and scan.stdout.split()[-1].startswith('all:'), scan.stderr
            found.update(scan.stdout.split()[:-1])
        read = {line for line in found if line.startswith('read:')}
        assert {'read:1', f'read:{server_pid(container)}'} <= read, f'environments read: {sorted(read)}'
        held = sorted(found - read)
        assert not held, f'secret variables still in a process environment (pid:name): {held}'
        # The control variables, a Kubernetes service link and the settings that name no secret are still the
        # server's (the two memory settings every container of this check is started with).
        kept = container.exec('sh', '-c', f'tr "\\0" "\\n" < /proc/{server_pid(container)}/environ '
                                          '| grep -c -e "^NEO4J_HOME=" -e "^NEO4J_CONF=" -e "^NEO4J_SERVICE_HOST=" '
                                          '-e "^NEO4J_server_memory_pagecache_size=" '
                                          '-e "^NEO4J_server_memory_heap_max__size="',
                              user=None if user else 'neo4j')
        assert kept.stdout.split() == ['5'], (kept.stdout, kept.stderr)
        conf = server_config_dir(container)
        stored = container.exec('grep', '-c', '-F', '-e', CANARY, '-e', JVM_SECRET, f'{conf}/neo4j.conf',
                                user='0').stdout.strip()
        assert stored == '2', f'the secret settings are not in {conf}/neo4j.conf'
        return ('first process tini; no process started by it holds NEO4J_AUTH, the password, the secret setting or '
                'the JVM argument with a secret; NEO4J_HOME, NEO4J_CONF, the service link and the two memory '
                f'settings kept; the secret settings in {conf}')
    finally:
        container.remove()


ENVIRONMENT_ARGS = ['--env', 'NEO4J_server_memory_pagecache_size=96m',
                    '--env', 'NEO4J_dbms_memory_transaction_total_max=512m',
                    '--env', 'NEO4J_dbms_security_oidc_corp_params=client_id=probe;client_secret=hidden',
                    '--env', 'NEO4J_dbms_security_oidc_corp_display__name=Corp',
                    '--env', 'NEO4J_dbms_ldap_system__Password=hidden', '--env', 'NEO4J_apoc_es_api__Token=hidden',
                    '--env', 'NEO4J_apoc_aws_Credentials=hidden', '--env', 'NEO4J_apoc_client__SECRET=hidden',
                    '--env', 'NEO4J_dbms_ssl_policy_https_private___key=hidden',
                    '--env', 'NEO4J_apoc_service_apiKey=hidden', '--env', 'NEO4J_apoc_service_api__key=hidden',
                    '--env', 'NEO4J_dbms_jvm_additional=-Djavax.net.ssl.keyStorePassword=x',
                    '--env', 'NEO4J_server_jvm_additional=-Dprobe.TOKEN=hidden', '--env', 'NEO4J_AUTH=neo4j/hidden-word',
                    '--env', 'NEO4J_SERVICE_HOST=10.0.0.1', '--env', 'OTHER_VARIABLE=kept']
PLAIN_SETTINGS = ['NEO4J_dbms_memory_transaction_total_max', 'NEO4J_server_memory_pagecache_size']
KEPT_ALWAYS = ['NEO4J_CONF', 'NEO4J_EDITION', 'NEO4J_HOME', 'NEO4J_SERVICE_HOST', 'NEO4J_TARBALL', 'OTHER_VARIABLE']


def environment_per_profile(image):
    """What the command the entrypoint starts inherits. By default, as with Neo4j's image, the setting variables stay,
    apart from the secret ones: a name with pass, secret, token, credential, private key or API key in it (whatever
    its case), every dbms.security.oidc setting, and a jvm.additional setting (server.jvm.additional, or the older
    dbms.jvm.additional) when its value has such a word. With the
    hardened profile no setting variable stays. The control variables, a Kubernetes service link and other
    variables always stay; under --user the first process's environment is read too and is the same."""
    found = {}
    for label, args, user in (('default as root', [], None), ('default as 7474', [], '7474:7474'),
                              ('hardened as root', HARDENED_VARIABLE, None),
                              ('hardened as 7474', HARDENED_VARIABLE, '7474:7474')):
        result = entrypoint_command(image, [*ENVIRONMENT_ARGS, *args],
                                    'echo ==own; env; echo ==first; tr "\\0" "\\n" < /proc/1/environ 2>/dev/null; true',
                                    user)
        assert result.returncode == 0 and '==own' in result.stdout, (label, result.stdout[-800:])
        own, first = result.stdout.split('==own\n', 1)[1].split('==first\n', 1)
        for where, text in (('own', own), ('first process', first)) if user else (('own', own),):
            names = sorted(line.split('=', 1)[0] for line in text.splitlines()
                           if line.startswith(('NEO4J_', 'OTHER_')) and '=' in line)
            expected = sorted(KEPT_ALWAYS + ([] if args else PLAIN_SETTINGS))
            assert names == expected, (label, where, names)
            assert 'hidden' not in text and 'keyStorePassword' not in text, (label, where)
        found[label] = len(names)
    return (f'default keeps {PLAIN_SETTINGS} and drops NEO4J_AUTH and the 11 secret variables; hardened '
            f'drops every setting variable; {KEPT_ALWAYS} always kept; variables left: {found}')


QUIET_PERIOD = 'internal.dbms.bolt.netty_server_shutdown_quiet_period_duration'
# The older name of the same setting, in whole seconds; the server migrates it to QUIET_PERIOD.
QUIET_PERIOD_SECONDS = 'internal.dbms.bolt.netty_server_shutdown_quiet_period'
GIVEN_QUIET_PERIOD = 2  # seconds; the Bolt server waits it twice at a stop


def hardened_bolt_start(work):
    """The docker run arguments of a hardened start that the server accepts without HTTP: Bolt over TLS only (no HTTP,
    HTTPS, routing, fleet discovery or Unix socket listener), with an ephemeral test certificate mounted at /tls and
    every setting given as a variable, so the entrypoint writes them all and then removes them from the environment."""
    certificates = tls_fixtures.Certificates(work / ('quiet-period-ca-' + uuid.uuid4().hex[:6]))
    chain, key, _ = certificates.issue('bolt')
    active = work / ('quiet-period-tls-' + uuid.uuid4().hex[:6])
    active.mkdir(mode=0o755)
    shutil.copyfile(chain, active / 'public.crt')
    shutil.copyfile(key, active / 'private.key')
    # Ephemeral fixture only: the run's directory is mode 0700; the server's user in the container needs to read it.
    (active / 'private.key').chmod(0o644)
    for folder in ('trusted', 'revoked'):
        (active / folder).mkdir()
    settings = {'dbms.security.hardened': 'true', 'server.http.enabled': 'false', 'server.https.enabled': 'false',
                'dbms.routing.enabled': 'false', 'server.fleet_discovery.enabled': 'false',
                'server.bolt.unix_socket_enabled': 'false', 'server.bolt.tls_level': 'REQUIRED'}
    prefix = 'dbms.ssl.policy.bolt.'
    settings.update({prefix + 'enabled': 'true', prefix + 'base_directory': '/tls', prefix + 'client_auth': 'NONE',
                     prefix + 'trust_all': 'false', prefix + 'trust_expired': 'false',
                     prefix + 'verify_hostname': 'true'})
    return ['--volume', f'{active}:/tls:ro', '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}', *smoke.env_args(settings)]


def wait_started(container):
    """Wait until the server of a container without HTTP has logged Started.; a container that exits fails."""
    deadline = wait_limit.deadline(at_least=150)
    while time.monotonic() < deadline:
        logs = container.logs()
        if any((m := smoke.LOG_LINE.match(line)) and m['message'].rstrip() == 'Started.' for line in logs.splitlines()):
            return
        if docker('inspect', '--format', '{{.State.Running}}', container.name).stdout.strip() != 'true':
            raise AssertionError('container exited: ' + logs[-1500:])
        time.sleep(1)
    raise AssertionError('the server did not log Started.: ' + container.logs()[-1500:])


def stop_with_given_quiet_period(image, work):
    """The image sets the Bolt shutdown quiet period to 0 s unless the operator gives one. Given as a variable, under
    its name or its older whole-seconds name, with the hardened profile (which removes every setting variable from the
    server's environment) and Bolt over TLS: the configuration the server reads holds the given value and no other,
    the variable is gone from the server's environment, and docker stop within Docker's documented grace takes the
    two quiet periods and still ends with a complete shutdown (exit code 0, Stopped. logged)."""
    start = hardened_bolt_start(work)
    found = []
    for setting, value in ((QUIET_PERIOD, f'{GIVEN_QUIET_PERIOD}s'), (QUIET_PERIOD_SECONDS, str(GIVEN_QUIET_PERIOD))):
        variable = smoke.env_name(setting)
        container = Container(image, [*start, '--env', f'{variable}={value}'])
        try:
            container.run(wait=False)
            wait_started(container)
            conf = server_config_dir(container)
            lines = container.exec('grep', '-h', 'netty_server_shutdown_quiet_period', f'{conf}/neo4j.conf',
                                   user='0').stdout.split()
            assert lines == [f'{setting}={value}'], f'{variable}: the configuration the server reads has {lines}'
            environ = container.exec('sh', '-c', f'tr "\\0" "\\n" < /proc/{server_pid(container)}/environ',
                                     user='neo4j').stdout.splitlines()
            assert any(line.startswith('NEO4J_HOME=') for line in environ), "the server's environment could not be read"
            held = [line.split('=', 1)[0] for line in environ if line.startswith(('NEO4J_dbms_', 'NEO4J_server_',
                                                                                   'NEO4J_internal_'))]
            assert not held, f"setting variables still in the server's environment: {held}"
            started = time.monotonic()
            docker('stop', '--timeout', grace(smoke.DOCKER_STOP_GRACE), container.name,
                   timeout=2 * wait_limit.seconds(at_least=60))
            took = time.monotonic() - started
            code = int(docker('inspect', '--format', '{{.State.ExitCode}}', container.name).stdout.strip())
            problem = smoke.stop_problem(code, container.logs())
            assert problem is None, f'{variable}: docker stop: {problem}'
            # Both quiet periods, less a margin for the clocks: a stop this quick ran with another quiet period.
            assert took >= 2 * GIVEN_QUIET_PERIOD - 0.5, (
                f'{variable}: docker stop took {took:.1f} s, less than two quiet periods of {GIVEN_QUIET_PERIOD} s')
            found.append(f"{setting}={value} alone in {conf}/neo4j.conf, no setting variable in the server's "
                         f'environment, docker stop exit code 0 after {took:.1f} s')
        finally:
            container.remove()
    return 'hardened profile, Bolt over TLS: ' + '; '.join(found)


def container_tree(container, path):
    """Owner, group, mode and kind of everything under a path of a container, running or not (docker cp reads it
    as an archive), keyed by the name relative to the path's parent."""
    archive = subprocess.run(['docker', 'cp', '--archive', f'{container.name}:{path}', '-'], check=True,
                             capture_output=True).stdout
    with tarfile.open(fileobj=io.BytesIO(archive)) as tar:
        return {member.name: (member.uid, member.gid, oct(member.mode & 0o7777),
                              'link' if member.issym() else 'folder' if member.isdir() else 'file')
                for member in tar.getmembers()}


def planted_data_link(image):
    """A server that is taken over replaces /data/dbms, which it owns, by a link to the configuration. The next root
    start changes the owner of nothing through that link: the configuration is still root's, and the log says the
    link was left alone."""
    container = Container(image, ['--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}'])
    try:
        container.run()
        before = container_tree(container, '/var/lib/neo4j/conf')
        planted = container.exec('sh', '-c', 'mv /data/dbms /data/dbms-moved && ln -s /var/lib/neo4j/conf /data/dbms',
                                 user='neo4j')
        assert planted.returncode == 0, planted.stderr
        docker('restart', '--timeout', grace(45), container.name, timeout=2 * wait_limit.seconds(at_least=60),
               check=False)
        deadline = wait_limit.deadline(at_least=60)
        while 'is a symbolic link and is left unchanged' not in container.logs() and time.monotonic() < deadline:
            if docker('inspect', '--format', '{{.State.Running}}', container.name).stdout.strip() != 'true':
                break
            time.sleep(1)
        docker('stop', '--timeout', grace(30), container.name, check=False, timeout=2 * wait_limit.seconds(at_least=60))
        after = container_tree(container, '/var/lib/neo4j/conf')
        changed = {name: (before.get(name), state) for name, state in after.items() if before.get(name) != state}
        loose = {name: state for name, state in after.items() if state[:2] != (0, 7474)}
        assert not changed and not loose, f'configuration changed through the link: {changed or loose}'
        assert '/data/dbms is a symbolic link and is left unchanged' in container.logs(), container.logs()[-800:]
        return ('/data/dbms -> conf planted by neo4j; after the next root start conf still root:neo4j, '
                f'{len(after)} entries unchanged')
    finally:
        container.remove()


def plugin_link_replaced(image):
    """A link planted as a plugin's file in a /plugins folder the server's user owns: the root start that installs
    the plugin replaces the link by the plugin's file and writes nothing through it."""
    target = '/var/lib/neo4j/packaging_info'
    volume = root_volume(image, f'ln -s {target} /config/genai.jar && chown -h 7474:7474 /config /config/genai.jar')
    try:
        result = entrypoint_command(image, ['--volume', f'{volume}:/plugins', '--env', 'NEO4J_PLUGINS=["genai"]'],
                                    f'head -c 2 {target} | od -An -c; echo ==; stat -c "%F %s" /plugins/genai.jar; '
                                    f'head -c 2 /plugins/genai.jar')
        assert result.returncode == 0 and '==' in result.stdout, result.stdout[-800:]
        product, plugin = result.stdout.split('==\n', 1)
        assert 'P   K' not in product.splitlines()[-1], f'{target} was overwritten through the link: {product[-200:]}'
        kind = plugin.strip().splitlines()[0]
        assert kind.startswith('regular file') and plugin.strip().endswith('PK'), plugin[-200:]
        return f'/plugins/genai.jar -> {target} replaced by the plugin ({kind}); {target} unchanged'
    finally:
        docker('volume', 'rm', volume, check=False)


def dump_config_no_link(image):
    """dump-config into a /conf folder the server's user owns, where neo4j.conf is a link to a file of the product:
    started as root, the copy replaces the link and never writes the product file through it."""
    target = '/var/lib/neo4j/packaging_info'
    volume = root_volume(image, f'ln -s {target} /config/neo4j.conf && chown -h 7474:7474 /config /config/neo4j.conf')
    container = Container(image, ['--volume', f'{volume}:/conf'], command=['dump-config'])
    try:
        container.run(wait=False)
        code = container.exited()
        written = subprocess.run(['docker', 'cp', f'{container.name}:{target}', '-'], check=True,
                                 capture_output=True).stdout
        with tarfile.open(fileobj=io.BytesIO(written)) as tar:
            content = tar.extractfile(tar.getmembers()[0]).read()
        assert content == container_file(image, target), f'{target} was written through the link by dump-config'
        assert code == 0 and 'Config Dumped' in container.logs(), (code, container.logs()[-800:])
        return f'dump-config (exit {code}) replaced the /conf/neo4j.conf link and left {target} unchanged'
    finally:
        container.remove()
        docker('volume', 'rm', volume, check=False)


LINKED_CONF = 'ln -s /tmp/elsewhere.conf /var/lib/neo4j/conf/linked.conf'
MULTI_LINKED_CONF = 'ln /var/lib/neo4j/packaging_info /var/lib/neo4j/conf/second-name.xml'  # one name in conf


def start_with_conf_entry(image, script, args, user=None):
    """A container whose image configuration gets an extra entry (made by a root shell before the entrypoint runs,
    as a derived image or an earlier compromise would leave it), then started through the entrypoint; with a user,
    the entrypoint runs as that user ID, as under --user."""
    entrypoint = f'su-exec {user} /startup/docker-entrypoint.sh' if user else '/startup/docker-entrypoint.sh'
    return Container(image, ['--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}', *args, '--entrypoint', 'sh'],
                     command=['-c', f'{script} && exec {entrypoint} neo4j'])


def hardened_conf_link_refused(image, script, named, user=None):
    """With the hardened profile, a symbolic link or a file with more than one hard link among the configuration
    files of the image stops the start, as root and as another user ID, before anything is written to the
    configuration."""
    container = start_with_conf_entry(image, f'{script} && stat -c "before %Y %s" /var/lib/neo4j/conf/neo4j.conf',
                                      HARDENED_VARIABLE, user)
    try:
        container.run(wait=False)
        try:
            code = container.exited(timeout=wait_limit.seconds(at_least=90))
        except subprocess.TimeoutExpired:
            raise AssertionError(f'still running after {wait_limit.seconds(at_least=90):g} s instead of refusing; '
                                 + container.logs()[-800:]) from None
        logs = container.logs()
        assert code != 0 and named in logs and 'dbms.security.hardened' in logs and 'the start is stopped' in logs, \
            (code, logs[-1500:])
        assert 'INFO  Starting...' not in logs, 'the server was started: ' + logs[-800:]
        return f'refused (exit {code}) before the server: {named} named in the log'
    finally:
        container.remove()


def default_conf_links_accepted(image):
    """Without the hardened profile a link and a multi-link file among the configuration files start as with Neo4j's
    image: the link is left as it is, and the multi-link file is left unchanged with a warning."""
    container = start_with_conf_entry(image, f'{LINKED_CONF} && {MULTI_LINKED_CONF}', [])
    try:
        container.run()
        link = container.exec('readlink', '/var/lib/neo4j/conf/linked.conf').stdout.strip()
        assert link == '/tmp/elsewhere.conf', link
        assert 'second-name.xml has more than one hard link' in container.logs(), container.logs()[-800:]
        return 'started; the link kept and the multi-link file left unchanged with a warning'
    finally:
        container.remove()


def configmap_conf(work, settings, extra=None):
    """A folder laid out as Kubernetes mounts a ConfigMap at /conf: neo4j.conf (and any extra file) a link through
    ..data into a hidden revision folder."""
    conf = work / ('configmap-' + uuid.uuid4().hex[:6])
    conf.mkdir()
    projected(conf, {'neo4j.conf': settings, **(extra or {})})
    return conf


def conf_mount_configmap_default(image, work, user=None):
    """A ConfigMap-shaped /conf (every file a symbolic link) starts by default, as with Neo4j's image, with its
    setting in force and the folder unchanged."""
    conf = configmap_conf(work, f'dbms.security.auth_minimum_password_length={MIN_PASSWORD_LENGTH}\n')
    before = host_state(conf)
    container = Container(image, [*(['--user', user] if user else []), '--volume', f'{conf}:/conf:ro',
                                  '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}'])
    try:
        container.run()
        refused = short_password_refused(container)
        private = conf_files_private(container, server_config_dir(container), owner_of(user))
        assert host_state(conf) == before, '/conf changed by the start'
        return f'started; the linked neo4j.conf in force ({refused}); {private}; /conf unchanged'
    finally:
        container.remove()


CONF_TREE_SCRIPT = ('cd "$NEO4J_CONF" && find . -mindepth 1 | sort && echo ---- && cat neo4j.conf && echo ---- && '
                    'cat sub/neo4j.conf')


def hardened_conf_mount_strict(image, work):
    """With the hardened profile a mounted /conf is read as a NEO4J_CONF folder is: its tree is copied with its
    structure, so a neo4j.conf in a sub-folder never replaces the top-level one, and links are followed, with the
    internals of a ConfigMap mount skipped. Without the profile the copy is Neo4j's: flat, links skipped."""
    conf = configmap_conf(work, 'dbms.security.hardened=true\ndbms.security.auth_minimum_password_length=11\n',
                          {'extra.conf': 'linked=yes\n'})
    (conf / 'sub').mkdir()
    (conf / 'sub' / 'neo4j.conf').write_text('dbms.security.auth_minimum_password_length=3\n')
    (conf / 'sub').chmod(0o755)
    (conf / 'sub' / 'neo4j.conf').chmod(0o644)
    found = {}
    for user in (None, '7474:7474'):
        result = entrypoint_command(image, ['--volume', f'{conf}:/conf:ro'], CONF_TREE_SCRIPT, user)
        assert result.returncode == 0, (user, result.stdout[-1500:])
        listing, top, sub = (part.strip() for part in result.stdout.split('----\n'))
        names = [line for line in listing.splitlines() if line.startswith('./')]
        assert './sub/neo4j.conf' in names and './extra.conf' in names and './neo4j.conf' in names, names
        assert not [name for name in names if '/..' in name], names
        assert 'auth_minimum_password_length=11' in top and 'auth_minimum_password_length=3' not in top, top
        assert 'dbms.security.hardened=true' in top and 'auth_minimum_password_length=3' in sub, (top, sub)
        found[user or 'root'] = len(names)
    return (f'tree kept (sub/neo4j.conf beside the top-level neo4j.conf, linked files copied, ..data skipped), as '
            f'root and as 7474: {found}')


def hardened_conf_mount_refused(image, script, args, *expected, default_starts=False):
    """A /conf folder, prepared in a volume by a root shell, that the hardened profile refuses, with the entry named
    in the log; the same folder without the profile is copied as Neo4j's image copies it."""
    volume = root_volume(image, script)
    try:
        code = refused_start(image, [*args, '--volume', f'{volume}:/conf:ro',
                                     '--env', f'NEO4J_AUTH=neo4j/{smoke.PASSWORD}'], *expected, 'the start is stopped')
        further = ''
        if default_starts:
            plain = entrypoint_command(image, ['--volume', f'{volume}:/conf:ro'], 'ls "$NEO4J_CONF"')
            assert plain.returncode == 0 and 'neo4j.conf' in plain.stdout.split(), plain.stdout[-800:]
            further = '; without the profile the same folder is accepted'
        return f'refused (exit {code}): "{expected[0]}" in the log{further}'
    finally:
        docker('volume', 'rm', volume, check=False)


def archive_modes():
    """The Unix archive gives no world-writable or set-ID entry; the Windows archive has the same layout. Static only."""
    unix = smoke.ROOT / 'distribution/target' / f'dozerdb-{smoke.VERSION}-unix.tar.gz'
    windows = smoke.ROOT / 'distribution/target' / f'dozerdb-{smoke.VERSION}-windows.zip'
    with tarfile.open(unix) as tar:
        members = tar.getmembers()
    unsafe = [m.name for m in members if m.mode & 0o002 or m.mode & 0o6000]
    assert not unsafe, unsafe
    with ZipFile(windows) as archive:
        names = archive.namelist()
    tops = {name.split('/', 2)[1] for name in names if name.count('/') >= 2}
    for directory in ('bin', 'conf', 'lib', 'data', 'logs', 'plugins'):
        assert directory in tops, (directory, sorted(tops))
    return (f'{len(members)} Unix entries without world-write or set-ID bits; Windows archive layout present '
            '(static inspection, no Windows runtime)')


def packaging_checks(image, work):
    probes = EvidenceProbes('docker-packaging')
    probes.run('image-filesystem', lambda: image_filesystem(image))
    probes.run('image-build-tools', lambda: image_tools(image))
    probes.run('product-read-only', lambda: product_read_only(image))
    probes.run('root-mode-private-runtime', lambda: root_mode(image, work))
    probes.run('user-neo4j', lambda: user_mode(image, '7474:7474'))
    probes.run('user-arbitrary-root-group', lambda: user_mode(image, '12345:0'))
    probes.run('user-arbitrary-own-volumes', lambda: user_mode(image, '12345:12345', prepare='12345:12345'))
    # Neo4j's documented non-root form: --user with only /data and /logs mounted.
    probes.run('user-own-data-and-logs-only', lambda: user_mode(image, '12345:12345', prepare='12345:12345',
                                                                 paths=('/data', '/logs'), expect=metrics_private))
    probes.run('restart-read-only-ssl', lambda: restart_read_only_ssl(image, work))
    probes.run('conf-variable-read-only', lambda: conf_variable_read_only(image, work))
    probes.run('conf-variable-hardened', lambda: conf_variable_hardened(image, work))
    probes.run('conf-variable-unreadable-refused', lambda: conf_unreadable_refused(image, '/config'))
    probes.run('conf-mount-unreadable-refused', lambda: conf_unreadable_refused(image, '/conf'))
    probes.run('conf-variable-links-followed', lambda: conf_variable_links_followed(image, work))
    probes.run('conf-variable-helm-user', lambda: helm_layout(image, work, '7474:7474'))
    probes.run('conf-variable-helm-root', lambda: helm_layout(image, work))
    probes.run('conf-variable-helm-root-group', lambda: helm_layout(image, work, group_only=True))
    probes.run('conf-variable-root-only-refused', lambda: conf_variable_root_only_refused(image, work))
    probes.run('conf-variable-helm-service-links', lambda: helm_service_links(image, work))
    probes.run('conf-variable-environ-not-copied', lambda: environ_not_copied(image))
    probes.run('conf-variable-secret-hard-link', lambda: secret_hard_link_left_out(image, 'NEO4J_AUTH_PATH'))
    probes.run('conf-variable-secret-file-hard-link', lambda: secret_hard_link_left_out(image, 'NEO4J_AUTH_FILE'))
    probes.run('conf-variable-secret-root-only-link', lambda: secret_hard_link_left_out(
        image, 'NEO4J_AUTH_PATH', private=True))
    probes.run('conf-variable-secret-unreadable-left-out', lambda: secret_unreadable_left_out(image))
    probes.run('conf-variable-secret-bind-mount', lambda: secret_bind_mount_left_out(image, work))
    probes.run('conf-variable-link-loop-refused', lambda: link_loop_refused(image))
    probes.run('conf-variable-contains-conf-refused', lambda: conf_variable_overlap_refused(
        image, work, '/var/lib/neo4j', None))
    probes.run('conf-variable-inside-conf-refused', lambda: conf_variable_overlap_refused(
        image, work, '/var/lib/neo4j/conf/extra', '/var/lib/neo4j/conf/extra'))
    probes.run('conf-variable-broken-link-refused', lambda: conf_variable_entry_refused(
        image, 'mkdir /config/neo4j.conf && ln -s ../missing /config/neo4j.conf/dbms.security.hardened', [],
        '/config/neo4j.conf/dbms.security.hardened is a broken symbolic link'))
    probes.run('conf-variable-special-file-refused', lambda: conf_variable_entry_refused(
        image, 'mkdir /config/extra && mkfifo /config/extra/pipe', [],
        '/config/extra/pipe is not a regular file or a folder'))
    probes.run('conf-variable-unreadable-folder-refused', lambda: conf_variable_entry_refused(
        image, 'mkdir -m 700 /config/private && echo x > /config/private/notes', ['--user', '7474:7474'],
        '/config/private is not readable for user 7474'))
    probes.run('conf-variable-setting-clash-refused', lambda: conf_variable_entry_refused(
        image, 'mkdir -p /config/neo4j.conf/dbms.security.auth_max_failed_attempts',
        ['--env', f'NEO4J_dbms_security_auth__max__failed__attempts={MAX_FAILED_ATTEMPTS}'],
        'The setting dbms.security.auth_max_failed_attempts cannot be written'))
    probes.run('conf-mount-private', lambda: conf_mount_private(image, work))
    probes.run('conf-mount-user', lambda: conf_mount_private(image, work, '7474:7474'))
    probes.run('shared-tmp-kept', lambda: shared_tmp_kept(image))
    probes.run('private-directories-after-restart', lambda: user_mode(
        image, '12345:12345', prepare='12345:12345', paths=('/data', '/logs'),
        expect=private_dirs_after_restart(), args=secret_setting(work)))
    probes.run('restart-hard-link-skipped', lambda: hard_link_skipped(image))
    probes.run('password-argument-file', lambda: password_argument_file(image))
    probes.run('secrets-not-printed', lambda: secrets_not_printed(image, work))
    probes.run('invalid-auth-redacted', lambda: invalid_auth_redacted(image))
    probes.run('user-arbitrary-refused', lambda: user_refused(image))
    probes.run('user-plugins-refused', lambda: plugins_refused(image))
    probes.run('bootstrap-password-rotation', lambda: bootstrap_rotation(image))
    probes.run('hardened-auth-off-refused', lambda: hardened_auth_off(image))
    probes.run('umask-per-profile', lambda: umask_per_profile(image, work))
    probes.run('conf-root-owned', lambda: conf_root_owned(image))
    probes.run('environment-scrubbed-root', lambda: environment_scrubbed(image))
    probes.run('environment-scrubbed-user', lambda: environment_scrubbed(image, '7474:7474'))
    probes.run('environment-per-profile', lambda: environment_per_profile(image))
    probes.run('stop-hardened-given-quiet-period', lambda: stop_with_given_quiet_period(image, work))
    probes.run('root-start-planted-data-link', lambda: planted_data_link(image))
    probes.run('root-plugin-install-planted-link', lambda: plugin_link_replaced(image))
    probes.run('dump-config-planted-link', lambda: dump_config_no_link(image))
    probes.run('conf-links-accepted-by-default', lambda: default_conf_links_accepted(image))
    probes.run('hardened-conf-link-refused', lambda: hardened_conf_link_refused(
        image, LINKED_CONF, '/var/lib/neo4j/conf/linked.conf'))
    probes.run('hardened-conf-multi-link-refused', lambda: hardened_conf_link_refused(
        image, MULTI_LINKED_CONF, '/var/lib/neo4j/conf/second-name.xml'))
    probes.run('hardened-conf-link-refused-user', lambda: hardened_conf_link_refused(
        image, LINKED_CONF, '/var/lib/neo4j/conf/linked.conf', '7474:7474'))
    probes.run('hardened-conf-multi-link-refused-user', lambda: hardened_conf_link_refused(
        image, MULTI_LINKED_CONF, '/var/lib/neo4j/conf/second-name.xml', '7474:7474'))
    probes.run('conf-mount-configmap-root', lambda: conf_mount_configmap_default(image, work))
    probes.run('conf-mount-configmap-user', lambda: conf_mount_configmap_default(image, work, '7474:7474'))
    probes.run('hardened-conf-mount-strict', lambda: hardened_conf_mount_strict(image, work))
    probes.run('hardened-conf-mount-broken-link-refused', lambda: hardened_conf_mount_refused(
        image, 'echo server.memory.pagecache.size=96m > /config/neo4j.conf && ln -s missing /config/extra.conf',
        HARDENED_VARIABLE, '/conf/extra.conf is a broken symbolic link', default_starts=True))
    probes.run('hardened-conf-mount-special-file-refused', lambda: hardened_conf_mount_refused(
        image, 'echo dbms.security.hardened=true > /config/neo4j.conf && mkfifo /config/pipe', [],
        '/conf/pipe is not a regular file or a folder'))
    probes.run('hardened-conf-mount-sub-folder-profile-refused', lambda: hardened_conf_mount_refused(
        image, 'mkdir /config/sub && echo dbms.security.hardened=true > /config/sub/neo4j.conf', [],
        'dbms.security.hardened is set only by a file'))
    static = EvidenceProbes('archives')
    static.run('archive-modes', archive_modes)
    return probes.failures + static.failures


def sha256(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def identity(image, forms):
    """Artifact, dependency, JVM, provider and image identity, recorded as observed; no certification is implied."""
    target = smoke.ROOT / 'distribution/target'
    unix = target / f'dozerdb-{smoke.VERSION}-unix.tar.gz'
    with tarfile.open(unix) as tar:
        jars = {Path(m.name).name: hashlib.sha256(tar.extractfile(m).read()).hexdigest()
                for m in tar.getmembers() if m.isfile() and m.name.endswith('.jar')}
    record = {
        'source': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=smoke.ROOT, text=True).strip(),
        'source_dirty': bool(subprocess.check_output(['git', 'status', '--porcelain'], cwd=smoke.ROOT, text=True).strip()),
        'upstream': smoke.CONFIG,
        'artifacts': {p.name: sha256(p) for p in sorted(target.glob('dozerdb-*')) if p.is_file()},
        'plugin_jar': {f'dozerdb-plugin-{smoke.VERSION}.jar': sha256(smoke.ROOT / 'plugin/target' / f'dozerdb-plugin-{smoke.VERSION}.jar')},
        'unix_archive_jars': jars,
        'platform': platform.platform(),
        'node': subprocess.check_output(['node', '--version'], text=True).strip(),
        'host_java': subprocess.run([str(Path(os.environ['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in os.environ
                                     else 'java', '-version'], capture_output=True, text=True).stderr.strip(),
        'vulnerability_review': 'inputs only (dependency and package inventories); no scan was run and no '
                                'certification is claimed',
    }
    if 'docker' in forms:
        inspect = json.loads(docker('image', 'inspect', image).stdout)[0]
        record['image'] = {'id': inspect['Id'], 'repo_digests': inspect.get('RepoDigests', []),
                           'architecture': inspect.get('Architecture'), 'layers': inspect['RootFS']['Layers']}
        record['image_java'] = image_shell(image, 'java -version 2>&1').stdout.strip()
        record['image_security_providers'] = image_shell(
            image, "grep '^security.provider' /opt/java/openjdk/conf/security/java.security").stdout.split()
        packages = image_shell(image, "dpkg-query -W -f '${Package} ${Version}\\n'").stdout.splitlines()
        record['image_packages'] = packages
        record['image_os'] = image_shell(image, '. /etc/os-release; echo $PRETTY_NAME').stdout.strip()
        # The bases as docker/Dockerfile names them, each with the digest the build takes.
        record['base_images_pinned'] = dockerfile.bases((smoke.ROOT / 'docker/Dockerfile').read_text())
    return record


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    subset = parser.add_mutually_exclusive_group()
    subset.add_argument('--recovery-only', action='store_true')
    subset.add_argument('--packaging-only', action='store_true')
    parser.add_argument('--image', default=None, help="image of the docker form (default: the line manifest's local_image)")
    parser.add_argument('--probe', action='append', default=[], help='run only this Docker packaging probe (repeatable)')
    parser.add_argument('forms', nargs='*', choices=('plugin', 'distribution', 'docker'))
    args = parser.parse_args(argv)
    image = smoke.release_line.default_image(args.image)
    EvidenceProbes.selected = tuple(args.probe)
    forms = args.forms or ('plugin', 'distribution', 'docker')
    work = smoke.scratch('recovery-' + uuid.uuid4().hex[:10], mode=0o700)
    record = {}
    failures = []
    if not args.packaging_only:
        for form in forms:
            failures.extend(recovery_checks(form, image, record))
    if not args.recovery_only and 'docker' in forms:
        failures.extend(packaging_checks(image, work))
    left = remaining()
    if left['containers'] or left['volumes']:
        print('FAIL cleanup: left behind', left, flush=True)
        failures.append('cleanup')
    evidence = {'scenarios': OBSERVATIONS, 'selected': list(args.probe), 'failures': failures, **record, 'identity': identity(image, forms),
                'cleanup': {'created_containers': len(CONTAINERS), 'created_volumes': len(VOLUMES),
                            'remaining': left}}
    written = smoke.evidence_file('recovery-check', work.name)
    written.write_text(json.dumps(evidence, indent=2) + '\n')
    print('EVIDENCE', written)
    # The fixtures and every installation's directory go with a passing run; a failed run keeps and names them.
    smoke.release_scratch(not failures)
    print('RESULT ' + ('FAIL' if failures else 'PASS'))
    return bool(failures)


if __name__ == '__main__':
    sys.exit(main())
