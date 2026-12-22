#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""Test packaged startup and its banner, authentication, databases, constraints, persistence, metrics and the DozerDB procedures,
and that docker stop with Docker's default grace ends the image's server with a complete shutdown."""
import argparse
import base64
import hashlib
import json
import os
import re
import runpy
from pathlib import Path
import shutil
import signal
import subprocess
import tarfile
import time
import urllib.error
import urllib.request
import uuid
from zipfile import ZipFile

import distribution_version
import host_ports
import release_line
import wait_limit

ROOT = Path(__file__).resolve().parent.parent
CONFIG = release_line.read_config()
# The distribution version the pins derive: every DozerDB JAR of every delivery form is named by it.
VERSION = release_line.pinned_version(CONFIG)
PASSWORD = 'DozerMigrationTest123'
AUTH = 'Basic ' + base64.b64encode(f'neo4j:{PASSWORD}'.encode()).decode()
# A log line that announces a DozerDB version (the banner, or one formatted differently), or the bootstrapper's warning
# that it could not read the version resource.
BANNER_MENTION = re.compile(r'\bDozerDB\s+(v?\d|version unknown)')
# Neo4j's user log line: timestamp, level, message.
LOG_LINE = re.compile(r'^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}[+-]\d{4} +[A-Z]+ +(?P<message>.*)$')
# Docker's documented default grace of docker stop and of docker compose: the seconds a container has after SIGTERM
# before it is killed. Not scaled by the wait limit: a container must stop within what an operator gets by default.
DOCKER_STOP_GRACE = 10

def banner(version):
    """The startup banner of a distribution version, split at the first hyphen: DozerDB <dozerdb> (Neo4j <tag>)."""
    neo4j_tag, dozerdb = distribution_version.split(version)
    return f'DozerDB {dozerdb} (Neo4j {neo4j_tag})'

def banner_problem(log, expected):
    """None when the server log of one start announces the release in exactly one line whose message is expected;
    otherwise what is wrong, naming every line that mentions a DozerDB version."""
    mentions = [line for line in log.splitlines() if BANNER_MENTION.search(line)]
    exact = [line for line in mentions if (m := LOG_LINE.match(line)) and m['message'].rstrip() == expected]
    if len(mentions) == 1 and len(exact) == 1:
        return None
    if not mentions:
        return f'no startup banner {expected!r} in the server log'
    return (f'expected exactly one startup banner line {expected!r} in the server log, found {len(mentions)}: '
            + '; '.join(repr(line) for line in mentions))

def components_problem(rows, neo4j_tag):
    """None when the rows of CALL dbms.components() (name, versions, edition) are Neo4j's own, as every delivery form
    returned them before the banner: one Neo4j Kernel row at the upstream tag with the edition Neo4j's way, and
    otherwise only Cypher rows with no edition (their versions are Neo4j's and differ between lines); DozerDB adds no
    row of its own. Otherwise what is wrong, listing the rows."""
    kernel = ['Neo4j Kernel', [neo4j_tag], 'enterprise']
    if [row for row in rows if row[0] == 'Neo4j Kernel'] != [kernel]:
        return f'dbms.components() must report one row {kernel}, found {rows}'
    if any(row[0] != 'Cypher' or row[2] != '' for row in rows if row[0] != 'Neo4j Kernel'):
        return f'dbms.components() must report only the Neo4j Kernel row and Cypher rows with no edition, found {rows}'
    return None

def discovery_problem(document, neo4j_tag):
    """None when the HTTP / document names DozerDB as the edition at the upstream Neo4j version, otherwise what is
    wrong. dbms.components() keeps Neo4j's value (components_problem)."""
    found = {key: document.get(key) for key in ('neo4j_version', 'neo4j_edition')}
    expected = {'neo4j_version': neo4j_tag, 'neo4j_edition': 'DozerDB'}
    return None if found == expected else f'GET / must report {expected}, found {found}'

def stop_problem(exit_code, log):
    """None when a container stopped with docker stop ended as a server that finished its shutdown: exit code 0 (the
    server's SIGTERM handler exits with 0) and Stopped. logged after the last Stopping... of the server log;
    otherwise what is wrong. Exit code 137 is the SIGKILL docker stop sends when the grace runs out."""
    messages = [m['message'].rstrip() for line in log.splitlines() if (m := LOG_LINE.match(line))]
    if exit_code == 137:
        return (f'the container ended with exit code 137: killed after the {DOCKER_STOP_GRACE} s grace of docker stop '
                'before the server finished its shutdown')
    if exit_code != 0:
        return f'the container ended with exit code {exit_code}, expected 0 after a complete shutdown'
    if 'Stopping...' not in messages:
        return 'no Stopping... in the server log: the server never began its shutdown'
    last = len(messages) - 1 - messages[::-1].index('Stopping...')
    if 'Stopped.' not in messages[last + 1:]:
        return 'no Stopped. after Stopping... in the server log: the server did not finish its shutdown'
    return None

def component_rows(result):
    """The rows of the HTTP API's result of CALL dbms.components()."""
    return [entry['row'] for entry in result['data']]

def run(*args, **kwargs):
    return subprocess.run([str(a) for a in args], check=True, **kwargs)

def port():
    """A port free on 127.0.0.1 now, for a server that must know it before it starts (host_ports.pick)."""
    return host_ports.pick()

def env_name(setting):
    """The NEO4J_* variable the image maps to a setting (docker-entrypoint.sh): '_' doubled, then '.' to '_'."""
    return 'NEO4J_' + setting.replace('_', '__').replace('.', '_')

def env_args(settings):
    """The docker run arguments that pass settings to the image as NEO4J_* variables."""
    return [arg for setting, value in settings.items() for arg in ('--env', f'{env_name(setting)}={value}')]

def parse_conf(text):
    """Settings of a neo4j.conf text: every uncommented key=value line, the last value of a key winning."""
    settings = {}
    for line in text.splitlines():
        line = line.strip()
        if line and not line.startswith('#') and '=' in line:
            key, value = line.split('=', 1)
            settings[key.strip()] = value.strip()
    return settings

def prometheus_settings(host, port):
    """The two settings that switch the Prometheus endpoint on at host:port (Operations Manual, "Expose metrics")."""
    return {'server.metrics.prometheus.enabled': 'true', 'server.metrics.prometheus.endpoint': f'{host}:{port}'}

# Every scratch directory this process created under .build, until release_scratch.
SCRATCH = []

def scratch(name, mode=0o777, base=None):
    """Create <base>/<name>, by default .build/<name>, a scratch directory of this run (a server's installation and
    logs, a check's fixtures), and remember it for release_scratch."""
    path = (base or ROOT / '.build') / name
    path.mkdir(parents=True, mode=mode)
    SCRATCH.append(path)
    return path

def release_scratch(passed, remove=None, say=print):
    """Dispose of the run's scratch directories once its result is known, and return those that remain. A run that
    passed removes them: nothing is left to inspect, and a server's directory holds a whole installation. A run that
    failed keeps them and prints `SCRATCH kept: <path>` for each. The result is never changed here: a directory
    that cannot be removed after a passing run is reported as `WARN scratch directory not removed: <path>: <error>`
    and the run still passes."""
    remove = remove or shutil.rmtree
    remaining = []
    for path in SCRATCH:
        if not path.exists():
            continue
        if passed:
            try:
                remove(path)
                continue
            except OSError as exc:
                say(f'WARN scratch directory not removed: {path}: {exc}')
        else:
            say(f'SCRATCH kept: {path}')
        remaining.append(path)
    SCRATCH.clear()
    return remaining

def evidence_file(check, run):
    """Where a check writes the evidence of a run: .build/logs/<check>/<run>.json, outside its scratch directory,
    so that the file a passing run names on its EVIDENCE line is still there for the release gate to copy. The
    evidence is unredacted (the gate copies a redacted version), so the file is created empty for its owner alone
    (0600, in a 0700 directory) before the check writes it. Nothing removes these files; they are pruned by hand."""
    path = ROOT / '.build/logs' / check / f'{run}.json'
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    path.parent.chmod(0o700)
    path.touch(mode=0o600)
    path.chmod(0o600)
    return path

def fetch(url, expected=None):
    dest = ROOT / '.build' / url.rsplit('/', 1)[-1]
    if not dest.exists():
        # Named by this process: another run may be downloading the same file into the shared .build.
        tmp = dest.with_suffix(f'{dest.suffix}.download-{os.getpid()}')
        run('curl', '--fail', '--silent', '--show-error', '--location', '--retry', '2', '--output', tmp, url)
        tmp.replace(dest)
    if expected and hashlib.sha256(dest.read_bytes()).hexdigest() != expected:
        raise RuntimeError(f'Checksum mismatch for {dest}; remove it and retry')
    return dest

class Server:
    def __init__(self, mode, image, docker_args=(), prometheus=False, settings=None):
        self.mode = mode
        self.image = image
        self.docker_args = list(docker_args)
        # Further settings for this run: written to neo4j.conf, or passed as NEO4J_* variables in docker mode.
        self.settings = dict(settings or {})
        self.id = f'dozer-smoke-{mode}-{uuid.uuid4().hex[:10]}'
        self.work = scratch(self.id)
        # With prometheus the server also serves the Prometheus endpoint, on the host port self.prometheus (the
        # container's 2004).
        self.metrics_endpoint = prometheus
        self.http = self.bolt = self.prometheus = None
        self.pick_ports()
        self.process = None
        self.console = None
        self.container = False
        self.volume = False
        if mode != 'docker':
            if mode == 'plugin':
                spec = CONFIG['pluginTestArchive']
                archive = fetch(spec['url'], spec['sha256'])
            else:
                archive = ROOT / 'distribution/target' / f'dozerdb-{VERSION}-unix.tar.gz'
                digest, filename = archive.with_name(archive.name+'.sha256').read_text().split()
                assert filename == archive.name and hashlib.sha256(archive.read_bytes()).hexdigest() == digest
            with tarfile.open(archive) as tar:
                # tar's data filter rejects paths escaping the scratch directory.
                tar.extractall(self.work, filter='data')
            homes = [p for p in self.work.iterdir() if p.is_dir()]
            assert len(homes) == 1, f'Expected one distribution root: {homes}'
            self.home = homes[0]
            if mode == 'plugin':
                jar = ROOT / 'plugin/target' / f'dozerdb-plugin-{VERSION}.jar'
                shutil.copy2(jar, self.home / 'lib' / jar.name)
                # Stock Browser ZIPs in web/ precede classpath resources upstream.
                (self.home / 'dozer-web').mkdir()
            else:
                libs = [p.name for p in (self.home / 'lib').glob('*.jar')]
                for component in ('core', 'browser', 'metrics', 'procedures', 'query-log'):
                    assert f'dozerdb-{component}-{VERSION}.jar' in libs, (component, libs)
                assert not any(n.startswith('dozerdb-plugin') for n in libs)
                assert 'simpleclient-0.16.0.jar' in libs
                assert (self.home / 'DOZERDB-NOTICE.txt').is_file()
                assert (self.home / 'web').is_dir()
            conf = self.home / 'conf/neo4j.conf'
            if mode == 'distribution':
                defaults = dict(line.split('=', 1) for line in conf.read_text().splitlines()
                                if '=' in line and not line.lstrip().startswith('#'))
                assert defaults.get('dbms.usage_report.enabled') == 'false'
                assert defaults.get('dbms.max_databases') == '100'
                bootstrap = f'CLASSPATH="$BASEDIR/lib/dozerdb-core-{VERSION}.jar:$CLASSPATH"'
                for launcher in ('neo4j', 'neo4j-admin'):
                    assert bootstrap in (self.home / 'bin' / launcher).read_text(), launcher
            # Keep JVM arguments from the packaged config, replace only test environment settings.
            settings = {
                'server.default_listen_address': '127.0.0.1',
                **self.port_settings(),
                'server.routing.listen_address': '127.0.0.1:0',
                'server.https.enabled': 'false',
                'server.memory.heap.initial_size': '256m',
                'server.memory.heap.max_size': '512m',
                'server.memory.pagecache.size': '128m',
                'dbms.security.auth_enabled': 'true',
                'dbms.max_databases': '100',
            }
            if mode == 'plugin':
                settings['internal.dbms.web_dir_path'] = 'dozer-web'
            settings.update(self.settings)
            self.write_conf(settings)
            run(self.home / 'bin/neo4j-admin', 'dbms', 'set-initial-password', PASSWORD, cwd=self.home)

    @property
    def url(self):
        return f'http://127.0.0.1:{self.http}'

    def pick_ports(self):
        """Pick the host ports the server must know before it starts; start() picks again when one is taken
        meanwhile. An archive's server binds them all (neo4j.conf); a container needs only its Bolt port in advance,
        for the address it advertises, and Docker assigns the HTTP and Prometheus ports at the start."""
        if self.mode == 'docker':
            self.bolt = host_ports.pick()
        else:
            ports = host_ports.pick(3)
            self.http, self.bolt = ports[:2]
            self.prometheus = ports[2] if self.metrics_endpoint else None

    def port_settings(self):
        """The settings that carry the picked host ports: neo4j.conf of an archive, NEO4J_* variables of a
        container."""
        if self.mode == 'docker':
            return {'server.bolt.advertised_address': f'127.0.0.1:{self.bolt}'}
        settings = {'server.http.listen_address': f'127.0.0.1:{self.http}',
                    'server.http.advertised_address': f'127.0.0.1:{self.http}',
                    'server.bolt.listen_address': f'127.0.0.1:{self.bolt}',
                    'server.bolt.advertised_address': f'127.0.0.1:{self.bolt}'}
        if self.prometheus:
            settings.update(prometheus_settings('127.0.0.1', self.prometheus))
        return settings

    def own_port_settings(self):
        """port_settings() without those the run's settings give a value of their own."""
        return {key: value for key, value in self.port_settings().items() if key not in self.settings}

    def write_conf(self, settings):
        """Set settings in the archive's neo4j.conf, replacing the lines of those already there."""
        conf = self.home / 'conf/neo4j.conf'
        text = '\n'.join(line for line in conf.read_text().splitlines()
                         if line.split('=', 1)[0].strip() not in settings)
        conf.write_text(text+'\n'+'\n'.join(f'{k}={v}' for k,v in settings.items())+'\n')

    def docker_publish(self):
        """The --publish arguments of the container, all on 127.0.0.1; Docker assigns every port not picked."""
        publish = [*host_ports.publish(7474), *host_ports.publish(7687, self.bolt)]
        if self.metrics_endpoint:
            publish += host_ports.publish(2004)
        return publish

    def read_published(self):
        """The host ports Docker assigned to the running container; a container that exited has none."""
        try:
            self.http = host_ports.published(self.id, 7474)
            if self.metrics_endpoint:
                self.prometheus = host_ports.published(self.id, 2004)
        except host_ports.NotRunning as error:
            raise RuntimeError(f'Server exited; inspect {self.work}') from error

    def repick(self):
        """New host ports after a start that failed on a taken one."""
        self.pick_ports()
        if self.mode != 'docker':
            self.write_conf(self.own_port_settings())

    def launch(self):
        """One start; PortInUse when a host port was taken, with nothing of this start left running."""
        if self.mode == 'docker':
            run('docker', 'volume', 'create', self.id, stdout=subprocess.DEVNULL)
            self.volume = True
            command = ['docker', 'run', '--detach', '--name', self.id, *self.docker_publish(),
                       '--volume', f'{self.id}:/data',
                       # An anonymous volume at /metrics (removed with the container): the image prepares that
                       # directory for the CSV exporter whether it is a volume, a bind mount or the container's own.
                       '--volume', '/metrics',
                       '--env', f'NEO4J_AUTH=neo4j/{PASSWORD}',
                       *env_args(self.own_port_settings()),
                       '--env', 'NEO4J_server_memory_heap_initial__size=256m',
                       '--env', 'NEO4J_server_memory_heap_max__size=512m',
                       '--env', 'NEO4J_server_memory_pagecache_size=128m']
            if self.metrics_endpoint:
                # The documented way: NEO4J_server_metrics_* variables plus a published port for the endpoint.
                command += env_args(prometheus_settings('0.0.0.0', 2004))
            command += env_args(self.settings)
            # A run that fails can still have created the container: close() removes it either way.
            self.container = True
            host_ports.docker_run([*command, *self.docker_args, self.image], self.id)
            self.read_published()
            self.wait()
            return
        self.console = (self.work / 'console.log').open('ab')
        offset = self.console.tell()
        self.process = subprocess.Popen([str(self.home / 'bin/neo4j'), 'console'],
                                        cwd=self.home, stdout=self.console,
                                        stderr=subprocess.STDOUT, start_new_session=True)
        try:
            self.wait()
        except RuntimeError:
            self.console.flush()
            with (self.work / 'console.log').open('rb') as console:
                console.seek(offset)
                output = console.read().decode(errors='replace')
            if host_ports.in_use(output):
                self.stop_process()
                raise host_ports.taken(output)
            raise

    def start(self):
        host_ports.retry(self.launch, self.repick)
        endpoints = f'{self.url}/browser/ bolt://127.0.0.1:{self.bolt}'
        if self.prometheus:
            endpoints += f' http://127.0.0.1:{self.prometheus}/metrics'
        print(f'RUNNING {self.mode}: {endpoints}', flush=True)

    def log(self):
        """The server's log so far: the console output, or the container's."""
        if self.mode == 'docker':
            return subprocess.run(['docker', 'logs', self.id], check=True, stdout=subprocess.PIPE,
                                  stderr=subprocess.STDOUT, text=True, errors='replace').stdout
        self.console.flush()
        return (self.work / 'console.log').read_text(errors='replace')

    def exec(self, *command):
        """Run a command inside the container and return its output."""
        return subprocess.run(['docker', 'exec', self.id, *command], check=True, capture_output=True, text=True).stdout

    def request(self, path, payload=None, auth=True):
        data = None if payload is None else json.dumps(payload).encode()
        headers = {'Content-Type': 'application/json'}
        if auth:
            headers['Authorization'] = AUTH
        with urllib.request.urlopen(urllib.request.Request(self.url+path, data=data, headers=headers),
                                    timeout=wait_limit.request()) as response:
            return response.read()

    def query(self, text, database='neo4j', error=False):
        result = json.loads(self.request(f'/db/{database}/tx/commit', {'statements':[{'statement':text}]}))
        if error:
            assert result['errors'], f'Expected constraint rejection: {text}'
            assert any('Constraint' in e['code'] for e in result['errors']), result['errors']
        else:
            assert not result['errors'], result['errors']
        return result['results']

    def wait(self):
        limit = wait_limit.seconds(at_least=150)
        deadline = time.monotonic()+limit
        last = None
        while time.monotonic() < deadline:
            try:
                self.query('RETURN 1')
                return
            except (OSError, AssertionError, ValueError) as exc:
                last = exc
                if self.process and self.process.poll() is not None:
                    raise RuntimeError(f'Server exited; inspect {self.work}/console.log') from exc
                time.sleep(1)
        raise RuntimeError(f'Server did not become ready within {limit:g} s; {self.work}: {last}')

    def stop_process(self):
        if self.process and self.process.poll() is None:
            os.killpg(self.process.pid, signal.SIGTERM)
            try:
                self.process.wait(timeout=wait_limit.seconds(at_least=45))
            except subprocess.TimeoutExpired:
                os.killpg(self.process.pid, signal.SIGKILL)
                self.process.wait()
        if self.console:
            self.console.close()
        self.process = None

    def restart(self):
        if self.mode == 'docker':
            run('docker', 'restart', '--timeout', str(round(wait_limit.seconds(at_least=45))), self.id)
            # Docker may assign other HTTP and Prometheus ports at a restart.
            self.read_published()
            self.wait()
        else:
            self.stop_process()
            self.start()

    def close(self):
        """Stop the server; a container (started or not) is removed before its named volume, which it holds."""
        self.stop_process()
        if self.container:
            with (self.work / 'docker.log').open('wb') as log:
                subprocess.run(['docker', 'logs', self.id], stdout=log, stderr=subprocess.STDOUT)
        if self.mode == 'docker' and (self.container or self.volume):
            host_ports.remove_container(self.id)
            self.container = False
        if self.volume:
            subprocess.run(['docker', 'volume', 'rm', self.id], check=True)

def verify_banner(server):
    """The first start announced the release in one log line, dbms.components() is Neo4j's as before, and GET / names
    DozerDB."""
    problem = banner_problem(server.log(), banner(VERSION))
    assert problem is None, f'{server.mode}: {problem}'
    neo4j_tag, _ = distribution_version.split(VERSION)
    rows = component_rows(server.query('CALL dbms.components() YIELD name, versions, edition RETURN name, versions, edition')[0])
    problem = components_problem(rows, neo4j_tag)
    assert problem is None, f'{server.mode}: {problem}'
    problem = discovery_problem(json.loads(server.request('/', auth=False)), neo4j_tag)
    assert problem is None, f'{server.mode}: {problem}'
    return 'startup banner, dbms.components, discovery edition'

def verify(server):
    banner_checks = verify_banner(server)
    try:
        server.request('/db/neo4j/tx/commit', {'statements':[{'statement':'RETURN 1'}]}, auth=False)
        raise AssertionError('Unauthenticated query unexpectedly accepted')
    except urllib.error.HTTPError as exc:
        assert exc.code == 401, exc.code
    if server.mode == 'docker':
        browser = server.work / 'browser.jar'
        run('docker', 'cp', f'{server.id}:/var/lib/neo4j/lib/dozerdb-browser-{VERSION}.jar', browser)
    else:
        component = 'plugin' if server.mode == 'plugin' else 'browser'
        browser = server.home / 'lib' / f'dozerdb-{component}-{VERSION}.jar'
    with ZipFile(browser) as jar:
        for resource in ['index.html', 'manifest.json', 'NOTICE.txt', 'LICENSES.txt']:
            assert server.request('/browser/'+resource) == jar.read('browser/'+resource), f'Customized Browser mismatch: {resource}'
        # The shipped Browser is the release's: its manifest carries the package version, the distribution version.
        manifest_version = json.loads(jar.read('browser/manifest.json')).get('version')
        assert manifest_version == VERSION, f'Browser manifest version {manifest_version!r}, expected {VERSION}'
    # Default metrics settings: the CSV exporter creates the metrics directory at startup and writes the first
    # rows after one server.metrics.csv.interval (30 s).
    if server.mode == 'docker':
        # The image owns /metrics and its entrypoint points server.directories.metrics there; the NEO4J_server_metrics_*
        # variables of the run reach neo4j.conf through the same mapping (checked here, served by the exporter below).
        conf = parse_conf(server.exec('cat', '/var/lib/neo4j/conf/neo4j.conf'))
        assert conf.get('server.directories.metrics') == '/metrics', conf.get('server.directories.metrics')
        if server.prometheus:
            for setting, value in prometheus_settings('0.0.0.0', 2004).items():
                assert conf.get(setting) == value, f'{setting}={conf.get(setting)} in the container, expected {value}'
        listing = lambda: server.exec('ls', '/metrics').split()
        deadline = wait_limit.deadline(at_least=90)
        while not any(name.endswith('.csv') for name in listing()):
            assert time.monotonic() < deadline, f'No CSV metrics written to /metrics in the container: {listing()}'
            time.sleep(1)
    else:
        metrics = server.home / 'metrics'
        assert metrics.is_dir(), f'Metrics directory missing: {metrics}'
        deadline = wait_limit.deadline(at_least=90)
        while not any(metrics.glob('*.csv')):
            assert time.monotonic() < deadline, f'No CSV metrics written to {metrics}'
            time.sleep(1)
    for database in ('migrationa', 'migrationb'):
        server.query(f'CREATE DATABASE {database}', 'system')
        deadline = wait_limit.deadline(at_least=60)
        while True:
            try:
                server.query('RETURN 1', database)
                break
            except AssertionError:
                if time.monotonic() >= deadline:
                    raise
                time.sleep(0.5)
    names = str(server.query('SHOW DATABASES', 'system'))
    assert 'migrationa' in names and 'migrationb' in names
    server.query('CREATE CONSTRAINT migration_required FOR (n:MigrationProbe) REQUIRE n.id IS NOT NULL', 'migrationa')
    server.query('CREATE CONSTRAINT migration_unique FOR (n:MigrationProbe) REQUIRE n.id IS UNIQUE', 'migrationa')
    server.query("CREATE (:MigrationProbe {id: 'saved'})", 'migrationa')
    server.query('CREATE (:MigrationProbe)', 'migrationa', error=True)
    server.query("CREATE (:MigrationProbe {id: 'saved'})", 'migrationa', error=True)
    assert server.query('MATCH (n:MigrationProbe) RETURN count(n)', 'migrationb')[0]['data'][0]['row'] == [0]
    server.restart()
    assert server.query('MATCH (n:MigrationProbe) RETURN n.id', 'migrationa')[0]['data'][0]['row'] == ['saved']
    assert len(server.query('SHOW CONSTRAINTS', 'migrationa')[0]['data']) == 2
    server.query('CREATE (:MigrationProbe)', 'migrationa', error=True)
    # The metrics module is active in every delivery form: the heap gauge is readable under Neo4j's JMX object name.
    heap = server.query('CALL dbms.queryJmx("neo4j.metrics:name=neo4j.dbms.vm.heap.used") YIELD attributes RETURN attributes.Value.value')[0]['data']
    assert heap and isinstance(heap[0]['row'][0], int) and heap[0]['row'][0] > 0, f'Heap metric over JMX: {heap}'
    checks = (f'{banner_checks}, heap metric over JMX, CSV metrics directory, '
              + verify_set_config_value(server) + ', ' + verify_administration_parameters(server) + ', '
              + verify_baseline_defaults(server) + ', ' + verify_no_telemetry(server))
    if server.prometheus:
        checks += ', ' + verify_prometheus(server)
    print(f'PASS {server.mode}: authentication, queries, two databases, isolation, existence/uniqueness constraints, restart persistence, customized Browser and notices, {checks}', flush=True)

def parameter_query(server, statement, parameters, username='neo4j', password=PASSWORD):
    """Execute an administration probe with explicit input parameters and credentials."""
    payload = {'statements': [{'statement': statement, 'parameters': parameters}]}
    token = base64.b64encode(f'{username}:{password}'.encode()).decode()
    request = urllib.request.Request(server.url + '/db/system/tx/commit',
                                     data=json.dumps(payload).encode(),
                                     headers={'Content-Type': 'application/json', 'Authorization': 'Basic ' + token})
    with urllib.request.urlopen(request, timeout=wait_limit.request(at_least=30)) as response:
        result = json.loads(response.read())
    assert not result['errors'], result['errors']
    return result['results']


def verify_administration_parameters(server):
    """Exercise parameter conversion and credential updates in every packaged delivery form."""
    database = {'release`database': 'ParameterProbe'}
    parameter_query(server, 'CREATE DATABASE $`release``database`', database)
    for command, status in [('STOP', 'offline'), ('START', 'online')]:
        parameter_query(server, command + ' DATABASE $`release``database`', database)
        rows = server.query('SHOW DATABASE parameterprobe YIELD requestedStatus RETURN requestedStatus', 'system')
        assert rows[0]['data'][0]['row'] == [status], rows
    parameter_query(server, 'DROP DATABASE $`release``database`', database)

    first, second, third = 'parameter-first-123', 'parameter-second-456', 'parameter-third-789'
    parameter_query(server, 'CREATE USER parameterprobe SET PASSWORD $`password``value` CHANGE NOT REQUIRED',
                    {'password`value': first})
    parameter_query(server, 'ALTER USER parameterprobe SET PASSWORD $`password``value` CHANGE NOT REQUIRED',
                    {'password`value': second})
    parameter_query(server, 'ALTER CURRENT USER SET PASSWORD FROM $`old``password` TO $`new``password`',
                    {'old`password': second, 'new`password': third}, 'parameterprobe', second)
    rows = parameter_query(server, 'SHOW CURRENT USER YIELD user RETURN user', {}, 'parameterprobe', third)
    assert rows[0]['data'][0]['row'] == ['parameterprobe'], rows
    server.query('DROP USER parameterprobe', 'system')

    parameter_query(server, 'CREATE USER parameterunicode SET PASSWORD $`密碼` CHANGE NOT REQUIRED',
                    {'密碼': first, 'dozerdbParameter_5bc678bc': 'unrelated-value'})
    rows = parameter_query(server, 'SHOW CURRENT USER YIELD user RETURN user', {}, 'parameterunicode', first)
    assert rows[0]['data'][0]['row'] == ['parameterunicode'], rows
    server.query('DROP USER parameterunicode', 'system')
    server.query("CREATE USER parameterliteral SET PASSWORD 'literal-password-123' CHANGE NOT REQUIRED", 'system')
    server.query('DROP USER parameterliteral', 'system')
    sentinel = 'administration_obfuscation_' + uuid.uuid4().hex
    server.query(f'RETURN 1 AS {sentinel}')
    deadline = wait_limit.deadline(at_least=15)
    while True:
        log = (server.exec('cat', '/logs/query.log') if server.mode == 'docker'
               else (server.home / 'logs/query.log').read_text())
        if sentinel in log:
            break
        assert time.monotonic() < deadline, 'Administration obfuscation sentinel missing from query.log'
        time.sleep(0.1)
    for secret in (first, second, third, 'literal-password-123'):
        assert secret not in log, 'Administration password leaked into query.log'
    return ('parameterized database lifecycle, quoted and Unicode credentials, '
            'current-user password change, password obfuscation')


SET_CONFIG_VALUE = {'name': 'dbms.setConfigValue', 'signature': 'dbms.setConfigValue(setting :: STRING, value :: STRING)',
                    'mode': 'DBMS', 'admin': True}

def listed_procedure(rows):
    """The one SHOW PROCEDURES row of dbms.setConfigValue as a dict of its yielded columns, from the HTTP API's result."""
    assert len(rows) == 1, f'SHOW PROCEDURES lists dbms.setConfigValue {len(rows)} times: {rows}'
    return dict(zip(('name', 'signature', 'mode', 'admin'), rows[0]['row']))

def verify_set_config_value(server):
    """The procedures module is active in every delivery form: SHOW PROCEDURES lists dbms.setConfigValue with Neo4j's
    signature, mode and admin marking, and a call changes a dynamic setting for the running server."""
    rows = server.query("SHOW PROCEDURES YIELD name, signature, mode, admin WHERE name = 'dbms.setConfigValue' "
                        "RETURN name, signature, mode, admin")[0]['data']
    assert listed_procedure(rows) == SET_CONFIG_VALUE, rows
    value = lambda: server.query("CALL dbms.listConfig('db.logs.query.enabled') YIELD value RETURN value")[0]['data'][0]['row'][0]
    before = value()
    server.query("CALL dbms.setConfigValue('db.logs.query.enabled', 'INFO')")
    assert value() == 'INFO', f'db.logs.query.enabled after dbms.setConfigValue: {value()}'
    server.query(f"CALL dbms.setConfigValue('db.logs.query.enabled', '{before}')")
    assert value() == before, f'db.logs.query.enabled restored: {value()}'
    return 'dbms.setConfigValue listed and applied'

FLEET_SETTING = 'dbms.fleet_manager.enabled'


def fleet_problem(line, setting_rows, procedure_rows):
    """What is wrong with fleet management on a calendar-line server that sets nothing about it: DozerDB turns it
    off unless the configuration sets it, because the module sends security log content and diagnostics off the
    server, so SHOW SETTINGS must give false and no fleetManagement.* procedure may be listed. The LTS line (Neo4j
    5.26) has no fleet management module.
    setting_rows: [[name, value]] for the setting; procedure_rows: [[name]] of fleetManagement.* procedures."""
    if line != 'calendar':
        return None
    if not setting_rows:
        return f'{FLEET_SETTING} is not declared by the server'
    value = setting_rows[0][1]
    if value != 'false':
        return f'{FLEET_SETTING} is {value!r}, expected false by default'
    if procedure_rows:
        return 'fleet management procedures are listed: ' + ', '.join(row[0] for row in procedure_rows)
    return None


def default_store_prefix(neo4j_tag):
    """How SHOW DATABASES's store column starts for a database created with the default db.format of this Neo4j
    tag: block from Neo4j 2026.11, aligned (record-aligned) before it and on 5.26."""
    year, month = (int(part) for part in neo4j_tag.split('.')[:2])
    return 'block-' if (year, month) >= (2026, 11) else 'record-aligned'


def store_format_problem(database, store, neo4j_tag):
    """A database created on this Neo4j tag has the store format the tag defaults to (default_store_prefix)."""
    expected = default_store_prefix(neo4j_tag)
    if not isinstance(store, str) or not store.startswith(expected):
        return f'{database} has store {store!r}, expected the default format of Neo4j {neo4j_tag} ({expected}...)'
    return None


def verify_baseline_defaults(server):
    """Fleet management off without its procedures, and a database created here in the line's default store
    format."""
    manifest = release_line.load_manifest(release_line.MANIFEST)
    line = manifest.line
    settings = server.query(f"SHOW SETTINGS YIELD name, value WHERE name = '{FLEET_SETTING}' RETURN name, value")
    procedures = server.query("SHOW PROCEDURES YIELD name WHERE name STARTS WITH 'fleetManagement.' RETURN name")
    problem = fleet_problem(line, [r['row'] for r in settings[0]['data']], [r['row'] for r in procedures[0]['data']])
    assert problem is None, f'{server.mode}: {problem}'
    stores = server.query("SHOW DATABASES YIELD name, store WHERE name = 'migrationa' RETURN store", 'system')
    store = stores[0]['data'][0]['row'][0] if stores[0]['data'] else None
    problem = store_format_problem('migrationa', store, manifest.neo4j_tag)
    assert problem is None, f'{server.mode}: {problem}'
    return ('fleet management off' if line == 'calendar' else 'no fleet management') + f', new database {store}'


REPORTING_SETTINGS = ('client.allow_telemetry', 'dbms.usage_report.enabled')


def reporting_problem(setting_rows):
    """What is wrong with telemetry on a server whose settings say nothing about it: DozerDB turns Neo4j's usage
    report and the clients' consent to report off, also with a configuration file other than DozerDB's.
    setting_rows: [[name, value]] of REPORTING_SETTINGS."""
    values = dict(setting_rows)
    wrong = [f'{name} is {values.get(name)!r}' for name in REPORTING_SETTINGS if values.get(name) != 'false']
    return ', '.join(wrong) + ', expected false by default' if wrong else None


def verify_no_telemetry(server):
    """Neo4j's reporting is off by default, also in the plugin's stock Neo4j, whose configuration does not say so."""
    rows = server.query(f'SHOW SETTINGS YIELD name, value WHERE name IN {list(REPORTING_SETTINGS)} RETURN name, value')
    problem = reporting_problem([row['row'] for row in rows[0]['data']])
    assert problem is None, f'{server.mode}: {problem}'
    return 'telemetry off'


def verify_prometheus(server):
    """The Prometheus endpoint the settings switched on serves the heap gauge in the text format."""
    url = f'http://127.0.0.1:{server.prometheus}/metrics'
    try:
        with urllib.request.urlopen(url, timeout=wait_limit.request()) as response:
            assert response.status == 200, response.status
            text = response.read().decode()
    except OSError as exc:  # URLError and HTTPError are OSErrors
        raise AssertionError(f'Prometheus endpoint {url} did not answer: {exc}') from exc
    assert '# TYPE neo4j_dbms_vm_heap_used gauge\n' in text, f'Prometheus exposition at {url}:\n{text[:800]}'
    return 'Prometheus endpoint'

def verify_docker_stop(server):
    """docker stop with Docker's default grace ends the container as a complete shutdown (stop_problem)."""
    started = time.monotonic()
    run('docker', 'stop', '--timeout', str(DOCKER_STOP_GRACE), server.id, stdout=subprocess.DEVNULL)
    took = time.monotonic() - started
    exit_code = int(subprocess.run(['docker', 'inspect', '--format', '{{.State.ExitCode}}', server.id], check=True,
                                   capture_output=True, text=True).stdout.strip())
    problem = stop_problem(exit_code, server.log())
    assert problem is None, f'docker stop: {problem}'
    print(f'PASS docker: docker stop within the default {DOCKER_STOP_GRACE} s grace, exit code 0 after {took:.1f} s,'
          ' shutdown complete', flush=True)

def check(args):
    """Start the delivery form, verify it and stop it; anything that fails raises."""
    server = None
    try:
        image = release_line.default_image(args.image) if args.mode == 'docker' else None
        server = Server(args.mode, image, prometheus=True)
        lifecycle = (runpy.run_path(str(ROOT / 'scripts/check-kernel-lifecycle-runtime.py'))
                     if args.mode in ('plugin', 'distribution') else None)
        if lifecycle:
            lifecycle['configure'](server)
        server.start()
        if lifecycle:
            lifecycle['verify'](server)
        verify(server)
        if args.hold:
            print(f'HOLD for Browser verification: user neo4j, password {PASSWORD}', flush=True)
            while True:
                time.sleep(1)
        for database in ('migrationa', 'migrationb'):
            server.query(f'DROP DATABASE {database}', 'system')
        if args.mode == 'docker':
            verify_docker_stop(server)
    except KeyboardInterrupt:
        if not args.hold:
            raise
    finally:
        if server:
            server.close()

def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument('mode', choices=['plugin', 'distribution', 'docker'])
    parser.add_argument('--image', help="image of the docker form (default: the line manifest's local_image)")
    parser.add_argument('--hold', action='store_true', help='Keep validated server running for interactive Browser verification; Ctrl-C stops it')
    args = parser.parse_args(argv)
    signal.signal(signal.SIGTERM, lambda *_: (_ for _ in ()).throw(SystemExit(143)))
    passed = False
    try:
        check(args)
        passed = True
    finally:
        # The scratch directory goes with a run that passed, server stopped included; a failed run keeps it.
        release_scratch(passed)

if __name__ == '__main__':
    main()
