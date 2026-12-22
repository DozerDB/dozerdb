# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""Host ports of the packaged checks: a port another process takes between the pick and the start costs a new
start on new ports, never the check, and a start that fails leaves no container or volume behind.

The race is made deterministic by holding the picked port with a real socket before the start. Docker is the
FakeDocker command line below, which binds published host ports for real on 127.0.0.1."""
import contextlib
import functools
import hashlib
import http.server
import importlib.util
import io
import json
import os
import pathlib
import re
import shutil
import socket
import subprocess
import sys
import tarfile
import tempfile
import threading
import unittest
from unittest import mock

SCRIPTS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
import host_ports  # noqa: E402
import smoke  # noqa: E402
import tls_fixtures  # noqa: E402

REAL_RUN = subprocess.run


def load(script):
    spec = importlib.util.spec_from_file_location(script.replace('-', '_').removesuffix('.py'), SCRIPTS / script)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


secure = load('secure-connectors-check.py')
recovery = load('recovery-check.py')
metrics = load('metrics-check.py')
gate = load('release-gate.py')
import oidc_fixture  # noqa: E402


def hold(port):
    """Another process listening on 127.0.0.1:port."""
    sock = socket.socket()
    try:
        sock.bind(('127.0.0.1', port))
    except OSError:
        sock.close()
        raise
    sock.listen(1)
    return sock


def connects(port):
    try:
        socket.create_connection(('127.0.0.1', port), timeout=2).close()
    except OSError:
        return False
    return True


class FakeDocker:
    """The docker command line as the checks use it. A run creates its container before it binds the published
    host ports, so a run that fails on a taken port leaves a created container that keeps its named volumes in
    use, as Docker does. Published ports are bound for real on 127.0.0.1 (Docker assigns one for an empty host
    port) and held until the container is removed. Any other program runs for real."""

    IN_USE = ('docker: Error response from daemon: failed to set up container networking: driver failed programming '
              'external connectivity on endpoint {name} (0123abcd): failed to bind host port 127.0.0.1:{port}/tcp: '
              'address already in use\n\nRun \'docker run --help\' for more information\n')

    def __init__(self, fail_runs=0, error=None, exits=None):
        self.calls = []
        self.containers = {}
        self.volumes = set()
        self.fail_runs = fail_runs   # runs that fail with error before binding anything
        self.error = error
        self.exits = exits           # the log of a container that exits at once after its run

    def close(self):
        for container in self.containers.values():
            for sock in container['sockets']:
                sock.close()

    def runs(self, verb='run'):
        return [call for call in self.calls if call[1:2] == [verb]]

    def __call__(self, args, **kwargs):
        args = [str(a) for a in args]
        if args[0] != 'docker':
            return REAL_RUN(args, **kwargs)
        self.calls.append(args)
        code, out, err = self.docker(args[1:])
        text = kwargs.get('text') or kwargs.get('universal_newlines')
        result = subprocess.CompletedProcess(args, code, out if text else out.encode(), err if text else err.encode())
        if kwargs.get('check') and code:
            raise subprocess.CalledProcessError(code, args, result.stdout, result.stderr)
        return result

    def check_output(self, args, **kwargs):
        return self(args, check=True, capture_output=True, **kwargs).stdout

    def create(self, args):
        name = args[args.index('--name') + 1]
        mounts = [args[i + 1].split(':')[0] for i, a in enumerate(args) if a == '--volume']
        publishes = [args[i + 1].split(':') for i, a in enumerate(args) if a == '--publish']
        self.containers[name] = {'volumes': {m for m in mounts if not m.startswith('/')}, 'publishes': publishes,
                                 'ports': {}, 'sockets': [], 'args': args}
        return name

    def bind(self, name):
        container = self.containers[name]
        for host, port, target in container['publishes']:
            sock = socket.socket()
            try:
                sock.bind((host, int(port or 0)))
            except OSError:
                sock.close()
                for held in container['sockets']:
                    held.close()
                container['sockets'] = []
                return 125, '', self.IN_USE.format(name=name, port=port)
            sock.listen(1)
            container['sockets'].append(sock)
            container['ports'][target] = sock.getsockname()[1]
        return 0, name + '\n', ''

    def bind_host(self, name, host, port):
        sock = socket.socket()
        try:
            sock.bind((host, port))
        except OSError:
            sock.close()
            return 1, '', ''
        sock.listen(1)
        self.containers[name]['sockets'].append(sock)
        return 0, '', ''

    def docker(self, args):
        if args[0] == 'run':
            name = self.create(args)
            if self.fail_runs:
                self.fail_runs -= 1
                return 125, '', self.error
            if self.exits is not None:
                # The run succeeds; the server exits at once, and an exited container publishes nothing.
                self.containers[name].update(exited=True, log=self.exits)
                return 0, name + '\n', ''
            return self.bind(name)
        if args[0] == 'create':
            self.create(args)
            return 0, '', ''
        if args[0] == 'start':
            listen = [a.split('=', 1)[1] for a in self.containers[args[-1]]['args'] if a.startswith('--web.listen')]
            if '--network' in self.containers[args[-1]]['args'] and listen:
                # Prometheus on the host's network binds its listen address itself, and exits when it is taken.
                host, port = listen[0].rsplit(':', 1)
                code, _, _ = self.bind_host(args[-1], host, int(port))
                if code:
                    self.containers[args[-1]]['log'] = f'listen tcp {host}:{port}: bind: address already in use\n'
                return 0, '', ''
            return self.bind(args[-1])
        if args[0] == 'rm':
            container = self.containers.pop(args[-1], None)
            for sock in (container or {}).get('sockets', []):
                sock.close()
            return 0, '', ''
        if args[0] == 'port':
            container = self.containers.get(args[1])
            if container and container.get('settling'):
                # Right after a restart Docker can list the port before its new host binding.
                container['settling'] -= 1
                return 1, '', f"Error: no public port '{args[2]}' published for {args[1]}\n"

            port = container and container['ports'].get(args[2].split('/')[0])
            return (0, f'127.0.0.1:{port}\n', '') if port else (1, '', 'Error: No public port published\n')
        if args[:2] == ['volume', 'create']:
            self.volumes.add(args[2])
            return 0, args[2] + '\n', ''
        if args[:2] == ['volume', 'rm']:
            if any(args[2] in c['volumes'] for c in self.containers.values()):
                return 1, '', f'Error response from daemon: remove {args[2]}: volume is in use\n'
            self.volumes.discard(args[2])
            return 0, '', ''
        if args[0] == 'logs':
            if args[-1] not in self.containers:
                return 1, '', 'Error: No such container\n'
            return 0, self.containers[args[-1]].get('log', ''), ''
        if args[0] == 'inspect':
            if args[-1] not in self.containers:
                return 1, '', 'Error: No such object\n'
            return 0, 'false\n' if self.containers[args[-1]].get('exited') else 'true\n', ''
        if args[0] == 'restart':
            # Docker assigns the published ports again: an assigned host port can change.
            container = self.containers[args[-1]]
            for sock in container['sockets']:
                sock.close()
            container['sockets'], container['ports'] = [], {}
            code, out, err = self.bind(args[-1])
            container['settling'] = 2
            return code, out, err
        if args[0] == 'cp':
            return 0, '', ''
        raise AssertionError(f'unexpected docker {args}')


class DockerTestCase(unittest.TestCase):
    """Scratch directories under a temporary checkout root, docker replaced by a FakeDocker."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = pathlib.Path(directory.name)
        (self.root / '.build').mkdir()
        for patcher in (mock.patch.object(smoke, 'ROOT', self.root), mock.patch.object(smoke, 'SCRATCH', [])):
            patcher.start()
            self.addCleanup(patcher.stop)
        self.held = []
        self.addCleanup(lambda: [sock.close() for sock in self.held])
        self.output = io.StringIO()
        for stream in (contextlib.redirect_stdout(self.output), contextlib.redirect_stderr(self.output)):
            stream.__enter__()
            self.addCleanup(stream.__exit__, None, None, None)

    def docker(self, **kwargs):
        fake = FakeDocker(**kwargs)
        self.addCleanup(fake.close)
        for patcher in (mock.patch('subprocess.run', fake), mock.patch('subprocess.check_output', fake.check_output)):
            patcher.start()
            self.addCleanup(patcher.stop)
        return fake

    def take(self, port):
        self.held.append(hold(port))


def option(command, name):
    """Every value of a repeated docker run option."""
    return [command[i + 1] for i, value in enumerate(command) if value == name]


class SmokeDockerServerTests(DockerTestCase):
    def test_a_bolt_port_taken_before_the_start_costs_a_new_start_on_a_new_port(self):
        docker = self.docker()
        with mock.patch.object(smoke.Server, 'wait'):
            server = smoke.Server('docker', 'dozerdb:test', prometheus=True)
            taken = server.bolt
            self.take(taken)
            server.start()
            first, second = docker.runs()
            self.assertIn(['docker', 'rm', '--force', '--volumes', server.id],
                          docker.calls[docker.calls.index(first):docker.calls.index(second)])
            self.assertNotEqual(server.bolt, taken)
            self.assertIn(f'127.0.0.1:{taken}/tcp: address already in use); start 2 of {host_ports.ATTEMPTS}',
                          self.output.getvalue())
            self.assertIn(f'127.0.0.1:{server.bolt}:7687', option(second, '--publish'))
            self.assertIn(f'NEO4J_server_bolt_advertised__address=127.0.0.1:{server.bolt}', option(second, '--env'))
            server.close()
        self.assertEqual((docker.containers, docker.volumes), ({}, set()))

    def test_docker_assigns_the_http_and_prometheus_ports_and_the_server_reads_them_back(self):
        docker = self.docker()
        with mock.patch.object(smoke.Server, 'wait'):
            server = smoke.Server('docker', 'dozerdb:test', prometheus=True)
            server.start()
            publishes = option(docker.runs()[0], '--publish')
            self.assertIn('127.0.0.1::7474', publishes)
            self.assertIn('127.0.0.1::2004', publishes)
            ports = docker.containers[server.id]['ports']
            self.assertEqual(server.url, f'http://127.0.0.1:{ports["7474"]}')
            self.assertEqual(server.prometheus, ports['2004'])
            self.assertTrue(connects(server.prometheus))
            server.close()

    def test_a_restart_reads_back_the_ports_docker_assigns_again_once_it_lists_them(self):
        docker = self.docker()
        sleeps = []
        published = functools.partial(host_ports.published, sleep=sleeps.append)
        with mock.patch.object(smoke.Server, 'wait'), mock.patch.object(host_ports, 'published', published):
            server = smoke.Server('docker', 'dozerdb:test', prometheus=True)
            server.start()
            server.restart()
            ports = docker.containers[server.id]['ports']
            self.assertEqual(server.url, f'http://127.0.0.1:{ports["7474"]}')
            self.assertEqual(server.prometheus, ports['2004'])
            self.assertTrue(connects(server.http))
            server.close()
        # The fake lists the port twice without its binding after the restart: asked again twice.
        self.assertEqual(sleeps, [0.25, 0.25])

    def test_a_container_that_exits_before_docker_port_answers_reports_the_exit_at_once(self):
        docker = self.docker(exits='ERROR Failed to start Neo4j\n')
        with mock.patch.object(smoke.Server, 'wait'):
            server = smoke.Server('docker', 'dozerdb:test')
            with self.assertRaises(RuntimeError) as caught:
                server.start()
            server.close()
        self.assertIn('Server exited', str(caught.exception))
        self.assertEqual(len(docker.runs('port')), 1)
        self.assertEqual((docker.containers, docker.volumes), ({}, set()))

    def test_a_port_taken_on_every_start_fails_after_the_bounded_attempts_and_leaves_nothing(self):
        docker = self.docker()
        with mock.patch.object(smoke.Server, 'wait'), mock.patch.object(host_ports, 'pick') as pick:
            pick.side_effect = lambda count=1: self.held_port(count)
            server = smoke.Server('docker', 'dozerdb:test')
            with self.assertRaises(host_ports.PortInUse):
                server.start()
            server.close()
        self.assertEqual(len(docker.runs()), host_ports.ATTEMPTS)
        self.assertEqual((docker.containers, docker.volumes), ({}, set()))

    def held_port(self, count):
        ports = []
        for _ in range(count):
            sock = socket.socket()
            sock.bind(('127.0.0.1', 0))
            sock.listen(1)
            self.held.append(sock)
            ports.append(sock.getsockname()[1])
        return ports[0] if count == 1 else ports

    def test_a_run_that_fails_otherwise_is_not_retried_and_its_container_goes_before_its_volume(self):
        docker = self.docker(fail_runs=1, error='docker: Error response from daemon: no such image\n')
        with mock.patch.object(smoke.Server, 'wait'):
            server = smoke.Server('docker', 'dozerdb:test')
            with self.assertRaises(subprocess.CalledProcessError):
                server.start()
            server.close()
        self.assertEqual(len(docker.runs()), 1)
        self.assertEqual((docker.containers, docker.volumes), ({}, set()))


FAKE_NEO4J = '''#!{python}
# CLASSPATH="$BASEDIR/lib/dozerdb-core-{version}.jar:$CLASSPATH"
"""A server that binds the HTTP and Bolt listen addresses of conf/neo4j.conf, as Neo4j reports a taken one."""
import http.server, json, pathlib, socket, sys
home = pathlib.Path(__file__).resolve().parent.parent
conf = dict(line.split('=', 1) for line in (home / 'conf/neo4j.conf').read_text().splitlines() if '=' in line)
def address(setting):
    host, port = conf[setting].rsplit(':', 1)
    return host, int(port)
class Answer(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        self.rfile.read(int(self.headers['Content-Length']))
        body = json.dumps({{'results': [{{'columns': [], 'data': []}}], 'errors': []}}).encode()
        self.send_response(200)
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)
    def log_message(self, *args):
        pass
setting = 'server.bolt.listen_address'
try:
    bolt = socket.socket()
    bolt.bind(address(setting))
    bolt.listen(1)
    setting = 'server.http.listen_address'
    server = http.server.HTTPServer(address(setting), Answer)
except OSError:
    print('ERROR Address ' + conf[setting] + ' is already in use, cannot bind to it.', flush=True)
    sys.exit(1)
print('INFO  Started.', flush=True)
server.serve_forever()
'''


class ArchiveTestCase(DockerTestCase):
    """A distribution archive whose bin/neo4j is FAKE_NEO4J."""

    def setUp(self):
        super().setUp()
        version = smoke.VERSION
        home = self.root / 'build-home' / f'dozerdb-{version}'
        (home / 'lib').mkdir(parents=True)
        (home / 'bin').mkdir()
        (home / 'conf').mkdir()
        (home / 'web').mkdir()
        for component in ('core', 'browser', 'metrics', 'procedures', 'query-log'):
            (home / 'lib' / f'dozerdb-{component}-{version}.jar').touch()
        (home / 'lib/simpleclient-0.16.0.jar').touch()
        (home / 'DOZERDB-NOTICE.txt').touch()
        (home / 'conf/neo4j.conf').write_text('dbms.usage_report.enabled=false\ndbms.max_databases=100\n')
        (home / 'bin/neo4j').write_text(FAKE_NEO4J.format(python=sys.executable, version=version))
        (home / 'bin/neo4j-admin').write_text(f'#!/bin/sh\n# CLASSPATH="$BASEDIR/lib/dozerdb-core-{version}.jar:'
                                              '$CLASSPATH"\nexit 0\n')
        for launcher in ('neo4j', 'neo4j-admin'):
            (home / 'bin' / launcher).chmod(0o755)
        target = self.root / 'distribution/target'
        target.mkdir(parents=True)
        archive = target / f'dozerdb-{version}-unix.tar.gz'
        with tarfile.open(archive, 'w:gz') as tar:
            tar.add(home, arcname=home.name)
        (target / (archive.name + '.sha256')).write_text(
            f'{hashlib.sha256(archive.read_bytes()).hexdigest()}  {archive.name}\n')


class SmokeArchiveServerTests(ArchiveTestCase):
    """The archive forms: the server binds the ports written into neo4j.conf."""

    def test_a_bolt_port_taken_before_the_start_costs_a_new_start_on_new_ports_written_to_neo4j_conf(self):
        server = smoke.Server('distribution', None)
        try:
            taken = server.bolt
            self.take(taken)
            server.start()
            self.assertNotEqual(server.bolt, taken)
            conf = smoke.parse_conf((server.home / 'conf/neo4j.conf').read_text())
            self.assertEqual(conf['server.bolt.listen_address'], f'127.0.0.1:{server.bolt}')
            self.assertEqual(conf['server.bolt.advertised_address'], f'127.0.0.1:{server.bolt}')
            self.assertEqual(conf['server.http.listen_address'], f'127.0.0.1:{server.http}')
            self.assertEqual(server.query('RETURN 1'), [{'columns': [], 'data': []}])
        finally:
            server.close()


class TlsServerTests(DockerTestCase):
    def setUp(self):
        super().setUp()
        self.certificates = tls_fixtures.Certificates(self.root / 'ca')
        self.active = self.root / 'active'
        self.active.mkdir()

    def test_an_https_port_taken_before_the_start_costs_a_new_start_with_a_matching_advertised_address(self):
        docker = self.docker()
        with mock.patch.object(secure.TlsServer, 'wait'):
            server = secure.TlsServer('docker', 'dozerdb:test', self.certificates, self.active)
            taken = server.https
            self.take(taken)
            server.start()
            second = docker.runs()[-1]
            self.assertEqual(len(docker.runs()), 2)
            self.assertNotEqual(server.https, taken)
            self.assertIn(f'127.0.0.1:{server.https}:7473', option(second, '--publish'))
            self.assertIn(f'NEO4J_server_https_advertised__address=localhost:{server.https}', option(second, '--env'))
            self.assertIn(f'NEO4J_server_bolt_advertised__address=localhost:{server.bolt}', option(second, '--env'))
            self.assertEqual(server.url, f'https://localhost:{server.https}')
            server.close()
        self.assertEqual((docker.containers, docker.volumes), ({}, set()))

    def test_a_refused_start_that_could_not_publish_its_port_is_retried_not_taken_for_a_refusal(self):
        docker = self.docker()
        with mock.patch.object(secure.TlsServer, 'wait', side_effect=RuntimeError('Server exited')), \
                mock.patch.object(secure.TlsServer, 'log', return_value='hardened requires dbms.routing.enabled=false'):
            original = secure.TlsServer.__init__

            def taking(server, *args, **kwargs):
                original(server, *args, **kwargs)
                self.take(server.https)
            with mock.patch.object(secure.TlsServer, '__init__', taking):
                outcome = secure.refused_startup('docker', 'dozerdb:test', self.certificates, self.active,
                                                 {'dbms.routing.enabled': 'true'},
                                                 'hardened requires dbms.routing.enabled=false')
        self.assertEqual(outcome, 'startup refused: hardened requires dbms.routing.enabled=false')
        self.assertEqual(len(docker.runs()), 2)
        self.assertEqual((docker.containers, docker.volumes), ({}, set()))


class Answer(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200)
        self.send_header('Content-Length', '7')
        self.end_headers()
        self.wfile.write(b'content')

    def log_message(self, *args):
        pass


class TlsArchiveServerTests(ArchiveTestCase):
    """The archive forms of the TLS check, whose routing and HTTP ports must stay closed: they are reserved on
    127.0.0.1 while the server starts, and released for the probes that assert nothing listens on them."""

    def setUp(self):
        super().setUp()
        self.certificates = tls_fixtures.Certificates(self.root / 'ca')
        self.active = self.root / 'active'
        self.active.mkdir()
        self.server = secure.TlsServer('distribution', None, self.certificates, self.active)
        self.addCleanup(self.server.close)

    def beside(self, port, serve=False):
        """A listener on 0.0.0.0:port beside the reservation of 127.0.0.1:port, as a server that ignores its
        configured address binds it; a test the platform refuses it is skipped, since there is nothing to mask."""
        if serve:
            try:
                listener = http.server.HTTPServer(('0.0.0.0', port), Answer)  # SO_REUSEADDR
            except OSError:
                self.skipTest('this platform refuses a listener beside a reserved port')
            thread = threading.Thread(target=listener.serve_forever, daemon=True)
            thread.start()
            self.addCleanup(listener.server_close)
            self.addCleanup(listener.shutdown)
            return
        sock = socket.socket()
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind(('0.0.0.0', port))
        except OSError:
            sock.close()
            self.skipTest('this platform refuses a listener beside a reserved port')
        sock.listen(1)
        self.addCleanup(sock.close)

    def test_a_server_that_listens_on_a_port_expected_closed_fails_at_once_not_as_a_taken_port(self):
        # FAKE_NEO4J binds server.http.listen_address although the HTTP connector is off.
        with self.assertRaises(AssertionError) as caught:
            self.server.start()
        self.assertIn('the server tried to listen on a port expected closed', str(caught.exception))
        self.assertIn(f'127.0.0.1:{self.server.http}', str(caught.exception))
        self.assertNotIn('RETRY', self.output.getvalue())

    def test_the_routing_probe_sees_a_listener_on_any_address(self):
        self.held.append(hold(self.server.bolt))  # the Bolt control port answers
        self.beside(self.server.routing)
        with self.assertRaisesRegex(AssertionError, 'routing listener is open'):
            secure.routing_listener_closed(self.server)

    def test_the_http_probe_sees_a_listener_on_any_address(self):
        self.beside(self.server.http, serve=True)
        with self.assertRaisesRegex(AssertionError, 'Plaintext HTTP unexpectedly served content'):
            secure.http_closed(self.server)

    def test_the_closed_port_probes_pass_when_nothing_listens(self):
        self.held.append(hold(self.server.bolt))
        self.assertIn('nothing listens on the routing address', secure.routing_listener_closed(self.server))
        self.assertEqual(secure.http_closed(self.server), 'plaintext HTTP unavailable')


class RecoveryContainerTests(DockerTestCase):
    def test_docker_assigns_the_http_port_and_the_probe_reads_it_back(self):
        docker = self.docker()
        container = recovery.Container('dozerdb:test', ['--env', 'NEO4J_AUTH=none'])
        container.run(wait=False)
        self.assertIn('127.0.0.1::7474', option(docker.runs()[0], '--publish'))
        self.assertEqual(container.url, f'http://127.0.0.1:{docker.containers[container.name]["ports"]["7474"]}')
        container.remove()
        self.assertEqual(docker.containers, {})

    def test_a_run_that_fails_leaves_no_container(self):
        docker = self.docker(fail_runs=1, error='docker: Error response from daemon: no such image\n')
        container = recovery.Container('dozerdb:test', [])
        with self.assertRaises(subprocess.CalledProcessError):
            container.run(wait=False)
        container.remove()
        self.assertEqual(docker.containers, {})

    def test_a_container_that_exits_before_docker_port_answers_reports_its_exit_and_logs(self):
        docker = self.docker(exits='ERROR Failed to start Neo4j\n')
        container = recovery.Container('dozerdb:test', [])
        with self.assertRaises(AssertionError) as caught:
            container.run()
        container.remove()
        self.assertIn('container exited: ERROR Failed to start Neo4j', str(caught.exception))
        self.assertEqual(len(docker.runs('port')), 1)
        self.assertEqual(docker.containers, {})


class PrometheusContainerTests(DockerTestCase):
    def test_docker_assigns_the_prometheus_port_and_the_check_reads_it_back(self):
        docker = self.docker()
        work = self.root / 'work'
        work.mkdir()
        prometheus = metrics.PrometheusContainer('prom/prometheus:test', metrics.host_access('darwin'),
                                                 'host.docker.internal:2004', work)
        self.assertIn('127.0.0.1::9090', option(docker.runs('create')[0], '--publish'))
        self.assertEqual(prometheus.url,
                         f'http://127.0.0.1:{docker.containers[prometheus.name]["ports"]["9090"]}')
        prometheus.close()
        self.assertEqual(docker.containers, {})

    def test_on_the_hosts_network_a_taken_listen_port_costs_a_new_start_on_a_new_port(self):
        docker = self.docker()
        work = self.root / 'work'
        work.mkdir()
        taken = []
        original = host_ports.pick

        def pick(count=1):
            port = original()
            if not taken:
                taken.append(port)
                self.take(port)
            return port

        def ready(prometheus):
            # Prometheus answers once it listens; one that exited never does.
            if 'log' in docker.containers[prometheus.name]:
                raise OSError('connection refused')
        with mock.patch.object(host_ports, 'pick', pick), \
                mock.patch.object(metrics.PrometheusContainer, 'wait_ready', ready):
            prometheus = metrics.PrometheusContainer('prom/prometheus:test', metrics.host_access('linux'),
                                                     '127.0.0.1:2004', work)
        first, second = docker.runs('create')
        self.assertIn(f'--web.listen-address=127.0.0.1:{taken[0]}', first)
        self.assertNotEqual(prometheus.port, taken[0])
        self.assertIn(f'--web.listen-address=127.0.0.1:{prometheus.port}', second)
        self.assertTrue(connects(prometheus.port))
        prometheus.close()
        self.assertEqual(docker.containers, {})

    def test_a_start_that_fails_leaves_no_container(self):
        docker = self.docker()
        work = self.root / 'work'
        work.mkdir()
        with mock.patch.object(FakeDocker, 'bind', return_value=(1, '', 'Error: cannot start\n')):
            with self.assertRaises(subprocess.CalledProcessError):
                metrics.PrometheusContainer('prom/prometheus:test', metrics.host_access('darwin'),
                                            'host.docker.internal:2004', work)
        self.assertEqual(docker.containers, {})


class FakeCompose:
    """docker compose of the gate's stack: up publishes the services' host ports for real on 127.0.0.1, an empty
    host port assigned, and fails on a taken one as Docker reports it."""

    def __init__(self, test):
        self.test = test
        self.calls = []
        self.bound = {}

    def close(self):
        for sock in self.bound.values():
            sock.close()
        self.bound = {}

    def __call__(self, command, log, timeout, env=None):
        verb = command[command.index('--file') + 2:]
        while verb[0] == '--profile':
            verb = verb[2:]
        self.calls.append((verb, dict(env or {})))
        with log.open('a') as out:
            out.write('$ ' + ' '.join(command) + '\n')
            if verb[0] == 'up':
                for target, port in (('7474', ''), ('7687', env['DOZERDB_BOLT_PORT']), ('9090', ''), ('80', '')):
                    sock = socket.socket()
                    try:
                        sock.bind(('127.0.0.1', int(port or 0)))
                    except OSError:
                        sock.close()
                        out.write(FakeDocker.IN_USE.format(name='dozerdb', port=port))
                        return 1
                    sock.listen(1)
                    self.bound[target] = sock
            elif verb[0] in ('rm', 'down'):
                self.close()
        return 0

    def port(self, command, **kwargs):
        target = command[-1]
        return subprocess.CompletedProcess(command, 0, f'127.0.0.1:{self.bound[target].getsockname()[1]}\n', '')


class GateStackTests(DockerTestCase):
    def test_a_bolt_port_taken_before_compose_up_costs_a_new_up_on_a_new_port(self):
        compose = FakeCompose(self)
        self.addCleanup(compose.close)
        logs = self.root / 'logs'
        logs.mkdir()
        stack = gate.Stack('r1', 'dozerdb:test', True, logs)
        taken = int(stack.environment['DOZERDB_BOLT_PORT'])
        self.take(taken)
        with mock.patch.object(gate, 'run_logged', compose), \
                mock.patch.object(gate.subprocess, 'run', compose.port), \
                mock.patch.object(gate.Stack, 'dozerdb_answers'), mock.patch.object(gate.Stack, 'prometheus_scrapes'), \
                mock.patch.object(gate.Stack, 'graphite_stores'):
            rows = stack.start()
        self.assertEqual(rows[0].outcome.status, 'PASS', rows[0].outcome)
        ups = [env for verb, env in compose.calls if verb[0] == 'up']
        self.assertEqual(len(ups), 2)
        self.assertEqual(ups[0]['DOZERDB_BOLT_PORT'], str(taken))
        self.assertNotEqual(ups[1]['DOZERDB_BOLT_PORT'], str(taken))
        removed = [verb for verb, _ in compose.calls if verb[0] == 'rm']
        self.assertEqual(removed, [['rm', '--force', '--stop', '--volumes', 'dozerdb', 'prometheus', 'graphite']])
        self.assertEqual(stack.ports.bolt, int(ups[1]['DOZERDB_BOLT_PORT']))
        self.assertEqual(stack.context.origin, f'http://127.0.0.1:{compose.bound["7474"].getsockname()[1]}')
        self.assertEqual(stack.context.prometheus_url, f'http://127.0.0.1:{compose.bound["9090"].getsockname()[1]}')
        self.assertEqual(stack.graphite_url, f'http://127.0.0.1:{compose.bound["80"].getsockname()[1]}')

    def test_the_stack_definition_lets_docker_assign_every_port_nothing_has_to_know_in_advance(self):
        services = (gate.ROOT / 'scripts/stack/compose.yaml').read_text()
        for target in ('7474', '9090', '80'):
            self.assertIn(f'"127.0.0.1::{target}"', services)
        self.assertIn('"127.0.0.1:${DOZERDB_BOLT_PORT:?set by scripts/release-gate.py}:7687"', services)


FIXTURE_DOCKER = '''#!{python}
"""docker for Fixture.start: compose up binds the fixture's host ports for real and fails on a taken one."""
import json, os, pathlib, socket, sys, time
args = sys.argv[1:]
log = pathlib.Path(os.environ['FAKE_DOCKER_LOG'])
with log.open('a') as out:
    out.write(json.dumps({{'args': args, 'ports': [os.environ.get(k) for k in
                          ('OIDC_IDP_PORT', 'OIDC_HTTPS_PORT', 'OIDC_BOLT_PORT')]}}) + '\\n')
if args[0] == 'compose' and 'up' in args:
    for port in ('OIDC_IDP_PORT', 'OIDC_HTTPS_PORT', 'OIDC_BOLT_PORT'):
        sock = socket.socket()
        try:
            sock.bind(('127.0.0.1', int(os.environ[port])))
        except OSError:
            sys.stderr.write('Error response from daemon: failed to bind host port 127.0.0.1:'
                             + os.environ[port] + '/tcp: address already in use\\n')
            sys.exit(1)
        sock.close()
    sys.exit(0)
if args[0] == 'compose' and 'ps' in args:
    sys.exit(3)  # the test ends here, after the up that succeeded
if args[0] == 'compose' or args[0] in ('ps', 'volume') or args[:2] == ['volume', 'ls'] or args[:2] == ['network', 'ls']:
    sys.exit(0)
raise SystemExit('unexpected docker ' + ' '.join(args))
'''


class OidcFixtureTests(unittest.TestCase):
    def start_on_a_taken_port(self, seeded=False):
        """Start a prepared fixture whose identity provider port another process holds; the fixture, the ports
        it was given and the docker commands it ran."""
        directory = tempfile.TemporaryDirectory(prefix='oidc-port-race-')
        self.addCleanup(directory.cleanup)
        parent = pathlib.Path(directory.name).resolve()
        docker = parent / 'docker'
        docker.write_text(FIXTURE_DOCKER.format(python=sys.executable))
        docker.chmod(0o700)
        log = parent / 'docker.log'
        state = parent / 'fixture'
        state.mkdir(mode=0o700)
        (state / 'import').mkdir(mode=0o700)
        idp, https, bolt = host_ports.pick(3)
        config = {'schema': 1, 'directory': str(state), 'fixtureHash': oidc_fixture.fingerprint(),
                  'project': 'dozerdb-gate-oidc-test', 'owner': 'a' * 48, 'shared': False, 'image': 'sha256:db',
                  'runner': 'sha256:runner', 'platform': 'linux/arm64', 'keycloakPlatform': 'sha256:kc',
                  'idpHost': 'idp.t.test', 'dbHost': 'db.t.test', 'identities': {},
                  'userPasswords': {}, 'secrets': {'service': 's', 'operator': 'o'}, 'native': {'admin': 'n'}}
        config.update(oidc_fixture.port_configuration(config, idp, https, bolt))
        oidc_fixture.write_json(state / 'import/dozer-fixture-realm.json', oidc_fixture.realm(config))
        config['importHash'] = hashlib.sha256((state / 'import/dozer-fixture-realm.json').read_bytes()).hexdigest()
        oidc_fixture.write_json(state / 'private.json', config)
        if seeded:
            (state / 'seeded').touch()
        fixture = oidc_fixture.Fixture(state)
        sock = hold(idp)
        self.addCleanup(sock.close)
        environment = dict(os.environ, PATH=str(parent) + os.pathsep + os.environ['PATH'], FAKE_DOCKER_LOG=str(log))
        with mock.patch.dict(os.environ, environment, clear=True), contextlib.redirect_stdout(io.StringIO()):
            with self.assertRaises(RuntimeError) as caught:
                fixture.start()
        calls = [json.loads(line) for line in log.read_text().splitlines()]
        return fixture, (idp, https, bolt), calls, caught.exception

    def test_a_seeded_fixture_on_a_taken_port_fails_and_keeps_its_containers_and_volumes(self):
        fixture, _, calls, error = self.start_on_a_taken_port(seeded=True)
        self.assertIn('seeded fixture', str(error))
        self.assertEqual(len([call for call in calls if 'up' in call['args']]), 1)
        self.assertEqual([call['args'] for call in calls if 'rm' in call['args']], [])
        self.assertTrue((fixture.directory / 'seeded').exists())

    def test_an_identity_provider_port_taken_before_the_first_start_costs_a_new_start_on_new_ports(self):
        fixture, (idp, https, bolt), calls, _ = self.start_on_a_taken_port()
        state = fixture.directory
        ups = [call for call in calls if 'up' in call['args']]
        self.assertEqual(len(ups), 2)
        self.assertEqual(ups[0]['ports'], [str(idp), str(https), str(bolt)])
        self.assertNotIn(str(idp), ups[1]['ports'])
        between = calls[calls.index(ups[0]) + 1:calls.index(ups[1])]
        self.assertIn(['compose', '-p', 'dozerdb-gate-oidc-test', '-f', str(oidc_fixture.STACK), '--profile', 'oidc',
                       'rm', '--force', '--stop', '--volumes', 'keycloak', 'security-db'],
                      [call['args'] for call in between])
        moved = fixture.config
        self.assertEqual([str(moved['idpPort']), str(moved['httpsPort']), str(moved['boltPort'])], ups[1]['ports'])
        self.assertEqual(moved['idpOrigin'], f'https://idp.t.test:{moved["idpPort"]}')
        self.assertEqual(moved['redirect'], f'https://db.t.test:{moved["httpsPort"]}/browser/'
                                            '?idp_id=oidc-fixture&auth_flow_step=redirect_uri')
        realm = (state / 'import/dozer-fixture-realm.json').read_bytes()
        self.assertEqual(hashlib.sha256(realm).hexdigest(), moved['importHash'])
        self.assertIn(moved['redirect'].encode(), realm)
        self.assertEqual((state / 'import/dozer-fixture-realm.json').stat().st_mode & 0o777, 0o644)
        self.assertIn(f'idp.t.test:{moved["idpPort"]}:127.0.0.1', (state / 'host.curl').read_text())
        self.assertEqual(oidc_fixture.Fixture(state).config['idpPort'], moved['idpPort'])


class HostPortsTests(unittest.TestCase):
    def test_a_reserved_port_refuses_connections_and_cannot_be_taken(self):
        reservation = host_ports.Reservation()
        try:
            self.assertFalse(connects(reservation.port))
            with self.assertRaises(OSError):
                hold(reservation.port).close()
        finally:
            reservation.close()

    def test_the_messages_of_a_taken_port_are_recognised_and_others_are_not(self):
        for text in (FakeDocker.IN_USE.format(name='n', port=1),
                     'Bind for 127.0.0.1:7474 failed: port is already allocated',
                     'ports are not available: exposing port TCP 127.0.0.1:7474 -> 0.0.0.0:0',
                     'Address 127.0.0.1:7687 is already in use, cannot bind to it.',
                     'java.net.BindException: Address already in use'):
            self.assertTrue(host_ports.in_use(text), text)
        for text in ('Unable to register procedure, because the name `x` is already in use.',
                     'docker: Error response from daemon: no such image', ''):
            self.assertFalse(host_ports.in_use(text), text)


if __name__ == '__main__':
    unittest.main()
