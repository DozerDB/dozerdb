#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Packaged TLS and connector acceptance, invoked by the release gate; no Enterprise fixture."""
import argparse
import contextlib
import hashlib
import http.client
import http.server
import json
import os
from pathlib import Path
import platform
import shutil
import socket
import ssl
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid
from zipfile import ZipFile

import host_ports
import smoke
import wait_limit
from probes import Probes
from tls_fixtures import Certificates, command


OBSERVATIONS = []


class EvidenceProbes(Probes):
    def run(self, name, check):
        started = time.monotonic()
        passed = super().run(name, check)
        OBSERVATIONS.append({'form': self.form, 'scenario': name, 'status': 'PASS' if passed else 'FAIL',
                             'elapsed_seconds': round(time.monotonic() - started, 3)})
        return passed


class Provider(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path == '/redirect':
            self.send_response(302)
            self.send_header('Location', 'http://localhost/')
            self.end_headers()
            return
        self.send_response(200)
        self.end_headers()
        if self.path == '/slow':
            # A timing assertion, not a wait: the stall must outlast the product's 3 s read deadline
            # (fixtures/TrustedHttpsProbe.java), so it keeps its own value.
            time.sleep(5)
        body = b'x' * 2048 if self.path == '/large' else b'{"fixture":"trusted-provider"}'
        try:
            self.wfile.write(body)
        except (OSError, ssl.SSLError):
            pass

    def log_message(self, *args):
        pass


@contextlib.contextmanager
def provider(certificate, key):
    server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Provider)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(certificate, key)
    server.socket = context.wrap_socket(server.socket, server_side=True)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield server.server_port
    finally:
        server.shutdown()
        server.server_close()
        thread.join()


def jvm_probe(origin, ca, expected=True, reason=None, truststore=None):
    java = str(Path(os.environ['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in os.environ else 'java'
    trust_options = [] if truststore is None else [f'-Djavax.net.ssl.trustStore={truststore}',
                      '-Djavax.net.ssl.trustStoreType=PKCS12', '-Djavax.net.ssl.trustStorePassword=fixture-truststore']
    result = subprocess.run([java, *trust_options, '-cp', str(smoke.ROOT / 'core/target' / f'dozerdb-core-{smoke.VERSION}.jar'),
                             str(smoke.ROOT / 'scripts/fixtures/TrustedHttpsProbe.java'), origin, 'JVM' if truststore else str(ca)],
                            capture_output=True, text=True, timeout=wait_limit.seconds(at_least=12))
    if expected:
        assert result.returncode == 0 and 'trusted-provider' in result.stdout, result.stderr
    else:
        assert result.returncode != 0, 'Provider transport unexpectedly accepted ' + origin
        assert reason in result.stderr, result.stderr
    return 'verified provider response' if expected else 'rejected: ' + reason


def provider_checks(work, probes):
    certificates = Certificates(work / 'provider-ca')
    rogue = Certificates(work / 'untrusted-ca')
    good, key, leaf = certificates.issue('valid')
    expired, expired_key, _ = certificates.issue('expired', expired=True)
    with provider(good, key) as port:
        origin = f'https://localhost:{port}'
        probes.run('idp-trusted-chain', lambda: jvm_probe(origin, certificates.root))
        keytool = str(Path(os.environ['JAVA_HOME']) / 'bin/keytool') if 'JAVA_HOME' in os.environ else 'keytool'
        truststore = work / 'provider-trust.p12'
        command(keytool, '-importcert', '-noprompt', '-storetype', 'PKCS12', '-keystore', truststore,
                '-storepass', 'fixture-truststore', '-alias', 'fixture-ca', '-file', certificates.root)
        probes.run('idp-jvm-truststore', lambda: jvm_probe(origin, certificates.root, truststore=truststore))
        probes.run('idp-untrusted-ca', lambda: jvm_probe(origin, rogue.root, False, 'SSLHandshakeException'))
        probes.run('idp-hostname', lambda: jvm_probe(f'https://127.0.0.1:{port}', certificates.root, False, 'SSLHandshakeException'))
        probes.run('idp-plaintext', lambda: jvm_probe(f'http://localhost:{port}', certificates.root, False, 'HTTPS'))
        probes.run('idp-redirect', lambda: jvm_probe(origin + '/redirect', certificates.root, False, 'HTTP status'))
        probes.run('idp-response-bound', lambda: jvm_probe(origin + '/large', certificates.root, False, 'response limit'))
        probes.run('idp-read-deadline', lambda: jvm_probe(origin + '/slow', certificates.root, False, 'deadline'))
        probes.run('idp-positive-control', lambda: jvm_probe(origin, certificates.root))
    with provider(expired, expired_key) as port:
        probes.run('idp-expiry', lambda: jvm_probe(f'https://localhost:{port}', certificates.root, False, 'SSLHandshakeException'))
    with provider(leaf, key) as port:
        probes.run('idp-incomplete-chain', lambda: jvm_probe(f'https://localhost:{port}', certificates.root, False, 'SSLHandshakeException'))
    rotated, rotated_key, _ = certificates.issue('rotated')
    assert good.read_bytes() != rotated.read_bytes()
    with provider(rotated, rotated_key) as port:
        probes.run('idp-certificate-rotation', lambda: jvm_probe(f'https://localhost:{port}', certificates.root))
    return certificates.version


class TlsServer(smoke.Server):
    """Use the existing packaged-server harness, with authenticated HTTPS readiness."""
    def __init__(self, form, image, certificates, active, overrides=None, fault_certificate=False):
        self.fault_certificate = fault_certificate
        # Ports nothing may listen on, held until the probes of closed ports so that no other process opens them
        # meanwhile and a server that tries to listen there fails its start: the routing address, and the host's
        # HTTP port of an archive (its HTTP connector is off).
        self.closed = [host_ports.Reservation() for _ in range(1 if form == 'docker' else 2)]
        self.routing = self.closed[0].port
        self.ca = certificates.root
        self.context = ssl.create_default_context(cafile=self.ca)
        directory = '/tls' if form == 'docker' else str(active)
        settings = {
            'dbms.security.hardened': 'true', 'dbms.security.auth_enabled': 'true',
            'dbms.routing.enabled': 'false', 'server.routing.listen_address': f'127.0.0.1:{self.routing}',
            'server.http.enabled': 'false', 'server.https.enabled': 'true',
            'server.bolt.tls_level': 'REQUIRED',
        }
        if form == 'docker':
            settings['server.https.listen_address'] = '0.0.0.0:7473'
        for scope in ('bolt', 'https'):
            prefix = 'dbms.ssl.policy.' + scope + '.'
            settings.update({prefix + 'enabled': 'true', prefix + 'base_directory': directory,
                             prefix + 'client_auth': 'NONE', prefix + 'trust_all': 'false',
                             prefix + 'trust_expired': 'false', prefix + 'verify_hostname': 'true'})
        settings.update(overrides or {})
        super().__init__(form, image, docker_args=['--volume', f'{active}:/tls:ro'], settings=settings)

    @property
    def url(self):
        return f'https://localhost:{self.https}'

    def pick_ports(self):
        super().pick_ports()
        self.https = host_ports.pick()
        if self.mode != 'docker':
            self.http = self.closed[1].port

    def port_settings(self):
        """The HTTPS and Bolt addresses the server advertises name localhost, which its certificate is for."""
        settings = super().port_settings()
        settings.update({'server.https.advertised_address': f'localhost:{self.https}',
                         'server.bolt.advertised_address': f'localhost:{self.bolt}'})
        if self.mode != 'docker':
            settings['server.https.listen_address'] = f'127.0.0.1:{self.https}'
        return settings

    def docker_publish(self):
        return [*super().docker_publish(), *host_ports.publish(7473, self.https)]

    def launch(self):
        try:
            super().launch()
        except host_ports.PortInUse as error:
            host_ports.expect_closed(error, [reservation.port for reservation in self.closed])
            raise

    def release_closed(self):
        """Release the reservations of the ports expected closed, for the probes: a listener the server opened
        on any address of such a port then answers them."""
        for reservation in self.closed:
            reservation.close()

    def close(self):
        try:
            super().close()
        finally:
            self.release_closed()

    def wait(self):
        limit = wait_limit.seconds(at_least=150)
        deadline = time.monotonic() + limit
        while time.monotonic() < deadline:
            if self.mode == 'docker':
                running = self.exec_state()
            else:
                running = self.process.poll() is None
            if not running:
                raise RuntimeError('Server exited; inspect ' + str(self.work))
            if self.fault_certificate:
                # Only deliberately invalid-certificate tests use log readiness: a verified client must reject them.
                if ' INFO  Started.' in self.log():
                    return
            else:
                try:
                    self.query('RETURN 1')
                    return
                except (OSError, AssertionError, ValueError):
                    pass
            time.sleep(0.5)
        raise RuntimeError(f'Server not ready within {limit:g} s; inspect ' + str(self.work))

    def exec_state(self):
        return subprocess.check_output(['docker', 'inspect', '--format={{.State.Running}}', self.id], text=True).strip() == 'true'

    def request(self, path, payload=None, auth=True):
        data = None if payload is None else json.dumps(payload).encode()
        headers = {'Content-Type': 'application/json'}
        if auth:
            headers['Authorization'] = smoke.AUTH
        request = urllib.request.Request(self.url + path, data=data, headers=headers)
        with urllib.request.urlopen(request, context=self.context, timeout=wait_limit.request()) as response:
            return response.read()


def install_certificate(active, chain, key):
    active.mkdir(exist_ok=True, mode=0o755)
    shutil.copyfile(chain, active / 'public.crt')
    shutil.copyfile(key, active / 'private.key')
    # Ephemeral fixture only: the host run directory is mode 0700; the image's runtime UID needs read access.
    (active / 'private.key').chmod(0o644)
    (active / 'trusted').mkdir(exist_ok=True)
    (active / 'revoked').mkdir(exist_ok=True)


def bolt_probe(server, ca=None, hostname='localhost', mode='tls', expected=True, certificate_error=False):
    result = subprocess.run(['node', str(smoke.ROOT / 'scripts/secure-bolt-probe.mjs'),
                             f"{'neo4j' if mode == 'routing' else 'bolt'}://{hostname}:{server.bolt}", str(ca or server.ca), mode],
                            env={**os.environ, 'DOZERDB_TEST_PASSWORD': smoke.PASSWORD},
                            capture_output=True, text=True, timeout=wait_limit.seconds(at_least=15))
    if expected:
        assert result.returncode == 0 and 'authenticated query' in result.stdout, result.stderr
        return result.stdout.strip()
    assert result.returncode != 0, 'Bolt unexpectedly accepted disallowed transport'
    if certificate_error:
        assert any(word in result.stderr.lower() for word in ('certificate', 'altname', 'hostname', 'self-signed')), result.stderr
    return 'rejected invalid TLS trust' if certificate_error else 'rejected plaintext Bolt'


def https_rejection(server, ca=None, hostname='localhost'):
    context = ssl.create_default_context(cafile=ca or server.ca)
    try:
        urllib.request.urlopen(f'https://{hostname}:{server.https}/browser/', context=context,
                               timeout=wait_limit.request(at_least=5))
    except urllib.error.URLError as error:
        assert isinstance(error.reason, ssl.SSLCertVerificationError), repr(error)
        return 'certificate verification rejected'
    raise AssertionError('HTTPS accepted invalid certificate trust')


def http_closed(server):
    server.release_closed()
    try:
        # Not a wait limit: nothing listens on the port, so the connection is refused at once, and a timeout counts
        # as closed too; a longer value would only delay that answer.
        urllib.request.urlopen(f'http://127.0.0.1:{server.http}/', timeout=3)
    except (urllib.error.URLError, ConnectionError, http.client.RemoteDisconnected) as error:
        return 'plaintext HTTP unavailable'
    raise AssertionError('Plaintext HTTP unexpectedly served content')


def https_queries(server):
    result = server.query('RETURN 42 AS answer')[0]
    assert result['data'][0]['row'] == [42], result
    query_api = json.loads(server.request('/db/neo4j/query/v2', {'statement': 'RETURN 43 AS answer'}))
    assert query_api['data']['values'] == [[43]], query_api
    browser = server.request('/browser/', auth=False)
    assert b'<html' in browser.lower(), 'Packaged Browser was not served'
    try:
        server.request('/db/neo4j/query/v2', {'statement': 'RETURN 1'}, auth=False)
    except urllib.error.HTTPError as error:
        assert error.code == 401, error.code
    else:
        raise AssertionError('Unauthenticated Query API accepted')
    return 'authenticated transactional and Query API requests; Browser HTTPS assets; unauthenticated query refused'


def listening(server, port):
    """Whether a TCP connection to the server's own loopback port is accepted (inside the container for Docker)."""
    if server.mode == 'docker':
        return subprocess.run(['docker', 'exec', server.id, 'bash', '-c', f'exec 3<>/dev/tcp/127.0.0.1/{port}'],
                              capture_output=True, timeout=wait_limit.seconds(at_least=15)).returncode == 0
    try:
        socket.create_connection(('127.0.0.1', port), timeout=wait_limit.request(at_least=3)).close()
    except OSError:
        return False
    return True


def routing_listener_closed(server):
    """The hardened server sets dbms.routing.enabled=false, so nothing listens on the routing address."""
    server.release_closed()
    assert listening(server, 7687 if server.mode == 'docker' else server.bolt), 'the Bolt control port is not reachable'
    assert not listening(server, server.routing), 'the routing listener is open with dbms.routing.enabled=false'
    return f'nothing listens on the routing address 127.0.0.1:{server.routing}; the Bolt port answers'


def https_credential_case(server):
    """On one kept-alive HTTPS connection a case variant of the accepted Basic credential is refused."""
    accepted = smoke.AUTH
    index = max(i for i, character in enumerate(accepted) if character.isalpha())
    variant = accepted[:index] + accepted[index].swapcase() + accepted[index + 1:]
    assert variant != accepted and variant.lower() == accepted.lower()
    body = json.dumps({'statements': [{'statement': 'RETURN 1'}]})
    connection = http.client.HTTPSConnection('localhost', server.https, context=server.context,
                                             timeout=wait_limit.request())
    try:
        used = None
        for expected, authorization in ((200, accepted), (401, variant), (200, accepted), (401, variant)):
            connection.request('POST', '/db/neo4j/tx/commit', body=body,
                               headers={'Content-Type': 'application/json', 'Authorization': authorization})
            response = connection.getresponse()
            response.read()
            assert response.status == expected, f'expected {expected}, received {response.status}'
            assert not response.will_close and connection.sock is not None, 'the server ended the connection'
            used = used or connection.sock
            assert connection.sock is used, 'the requests did not share one connection'
    finally:
        connection.close()
    return 'one connection: accepted 200, case variant 401, accepted 200, case variant 401'


def runtime_policy_frozen(server):
    result = json.loads(server.request('/db/neo4j/tx/commit', {'statements': [
        {'statement': "CALL dbms.setConfigValue('dbms.ssl.policy.bolt.trust_all', 'true')"}]}))
    assert result['errors'] and 'hardened' in result['errors'][0]['message'], result
    result = json.loads(server.request('/db/neo4j/tx/commit', {'statements': [
        {'statement': "CALL dbms.setConfigValue('dbms.ssl.policy.bolt.trust_expired', '')"}]}))
    assert result['errors'] and 'hardened' in result['errors'][0]['message'], result
    result = json.loads(server.request('/db/neo4j/tx/commit', {'statements': [
        {'statement': "CALL dbms.setConfigValue('dbms.security.hardened', 'false')"}]}))
    assert result['errors'] and 'not dynamic' in result['errors'][0]['message'], result
    # Early raw query entries carry query text with its passwords before parsing.
    result = json.loads(server.request('/db/neo4j/tx/commit', {'statements': [
        {'statement': "CALL dbms.setConfigValue('db.logs.query.early_raw_logging_enabled', 'true')"}]}))
    assert result['errors'] and 'hardened' in result['errors'][0]['message'], result
    value = server.query("SHOW SETTINGS 'db.logs.query.early_raw_logging_enabled' YIELD value RETURN value")
    assert 'false' in json.dumps(value), value
    server.query('RETURN 1')
    return 'runtime weakening, reset and early raw query logging refused; authenticated HTTPS remains available'


def statement(server, text, database='neo4j'):
    """One statement over the authenticated HTTPS transactional endpoint: its rows, or its error messages."""
    result = json.loads(server.request(f'/db/{database}/tx/commit', {'statements': [{'statement': text}]}))
    rows = [entry['row'] for entry in result['results'][0]['data']] if result['results'] else []
    return rows, ' '.join(error['message'] for error in result['errors'])


def outbound_private_refused(server):
    """The hardened profile's default address blocklist: loopback and the link-local metadata address."""
    for url in ('http://127.0.0.1:1/rows.csv', 'http://169.254.169.254/latest/meta-data/', 'http://[::1]:1/rows.csv'):
        rows, errors = statement(server, f"LOAD CSV FROM '{url}' AS row RETURN row")
        assert not rows and 'is blocked via the configuration property internal.dbms.cypher_ip_blocklist' in errors, \
            (url, rows, errors)
    return 'LOAD CSV from loopback (IPv4, IPv6) and link-local addresses refused by the default blocklist'


def file_import_link_confined(server):
    """A link created inside the import directory while the server runs cannot lead a file import out of it."""
    rows, errors = statement(server, "CALL dbms.listConfig('server.directories.import') YIELD value RETURN value")
    assert rows and not errors, errors
    imports = rows[0][0]
    script = ('mkdir -p "$1" && printf "1\\n2\\n" > "$1/hardened-rows.csv" && rm -f "$1/hardened-escape.csv" && '
              'ln -s "$2" "$1/hardened-escape.csv" && chmod 644 "$1/hardened-rows.csv"')
    if server.mode == 'docker':
        subprocess.run(['docker', 'exec', '--user', 'root', server.id, 'sh', '-c', script, 'sh', imports,
                        '/var/lib/neo4j/conf/neo4j.conf'], check=True, capture_output=True)
    else:
        subprocess.run(['sh', '-c', script, 'sh', imports, str(server.home / 'conf/neo4j.conf')], check=True,
                       capture_output=True)
    rows, errors = statement(server, "LOAD CSV FROM 'file:///hardened-rows.csv' AS row RETURN row[0]")
    assert rows == [['1'], ['2']] and not errors, (rows, errors)
    rows, errors = statement(server, "LOAD CSV FROM 'file:///hardened-escape.csv' AS row RETURN row[0]")
    assert not rows and 'leads outside the import directory' in errors, (rows, errors)
    return 'a file inside the import directory loads; a link created after startup to neo4j.conf is refused'


def password_reset_requires_change(server):
    """An administrator's reset of another user's password without a CHANGE clause requires a change."""
    def system(text):
        rows, errors = statement(server, text, database='system')
        assert not errors, (text, errors)
        return rows
    system('CREATE OR REPLACE USER hardened_reset SET PASSWORD "first-password-1" CHANGE NOT REQUIRED')
    try:
        system('ALTER USER hardened_reset SET PASSWORD "second-password-2"')
        flag = system('SHOW USERS YIELD user, passwordChangeRequired WHERE user = "hardened_reset" '
                      'RETURN passwordChangeRequired')
        assert flag == [[True]], flag
    finally:
        system('DROP USER hardened_reset IF EXISTS')
    return 'ALTER USER ... SET PASSWORD without a CHANGE clause left passwordChangeRequired=true'


def refused_startup(form, image, certificates, active, overrides, diagnostic, unknown=None):
    """A start that must be refused with the diagnostic. Settings in unknown are names this Neo4j line does not
    declare: the archive forms add them to neo4j.conf after the fixture has set its password, because neo4j-admin
    refuses to read such a configuration too, and the probe is about the server's start."""
    unknown = unknown or {}
    server = TlsServer(form, image, certificates, active, {**overrides, **unknown} if form == 'docker' else overrides)
    started = False
    try:
        if form != 'docker' and unknown:
            with (server.home / 'conf/neo4j.conf').open('a') as config:
                config.write(''.join(f'{name}={value}\n' for name, value in unknown.items()))
        try:
            server.start()
            started = True
        except RuntimeError:
            pass
        assert not started, 'Configuration that must be refused started successfully'
        assert diagnostic in server.log(), 'Missing refusal diagnostic: ' + diagnostic + '; ' + server.log()[-1500:]
        return 'startup refused: ' + diagnostic
    finally:
        server.close()


def connector_inventory(server):
    expected = {'dbms.security.hardened': 'true', 'dbms.security.auth_enabled': 'true',
                'server.http.enabled': 'false', 'server.https.enabled': 'true',
                'server.bolt.enabled': 'true', 'server.bolt.tls_level': 'REQUIRED',
                'dbms.routing.enabled': 'false', 'server.routing.listen_address': f'127.0.0.1:{server.routing}',
                'server.bolt.additional_listen_addresses': '',
                'server.metrics.prometheus.enabled': 'false',
                'server.metrics.graphite.enabled': 'false'}
    names = ','.join("'" + name + "'" for name in expected)
    query = f"CALL dbms.listConfig() YIELD name, value WHERE name IN [{names}] RETURN name, value"
    actual = dict(item['row'] for item in server.query(query)[0]['data'])
    assert actual == expected, actual
    (server.work / 'connectors.json').write_text(json.dumps(actual, indent=2) + '\n')
    return json.dumps(actual, sort_keys=True)


def artifact_identity(server):
    components = {
        'core': ('org/dozerdb/security/HardenedConnectors.class',
                 'org/dozerdb/security/TrustedHttpsClient.class',
                 'org/neo4j/graphdb/factory/module/edition/DozerDbEditionModule.class'),
        'procedures': ('org/dozerdb/procedures/adapter/ConfigurationAdapter.class',),
    }
    identities = {}
    for component, entries in components.items():
        name = f'dozerdb-{component}-{smoke.VERSION}.jar'
        local = smoke.ROOT / component / 'target' / name
        expected = hashlib.sha256(local.read_bytes()).hexdigest()
        if server.mode == 'plugin':
            with ZipFile(local) as original, ZipFile(server.home / 'lib' / f'dozerdb-plugin-{smoke.VERSION}.jar') as deployed:
                for entry in entries:
                    assert original.read(entry) == deployed.read(entry), 'Shaded class differs from worktree build: ' + entry
        elif server.mode == 'distribution':
            assert hashlib.sha256((server.home / 'lib' / name).read_bytes()).hexdigest() == expected
        else:
            assert server.exec('sha256sum', '/var/lib/neo4j/lib/' + name).split()[0] == expected
        identities[component] = expected
    return json.dumps(identities, sort_keys=True)


def certificate_identity(server, leaf):
    pem = leaf.read_text()
    expected = hashlib.sha256(ssl.PEM_cert_to_DER_cert(pem)).hexdigest()
    for port in (server.https, server.bolt):
        with socket.create_connection(('localhost', port), timeout=wait_limit.request(at_least=5)) as connection:
            with server.context.wrap_socket(connection, server_hostname='localhost') as secured:
                assert hashlib.sha256(secured.getpeercert(binary_form=True)).hexdigest() == expected
    return 'both connectors present certificate SHA-256 ' + expected


def protocol_versions(server):
    context = ssl.create_default_context(cafile=server.ca)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.maximum_version = ssl.TLSVersion.TLSv1_2
    for port in (server.https, server.bolt):
        with socket.create_connection(('localhost', port), timeout=wait_limit.request(at_least=5)) as connection:
            with context.wrap_socket(connection, server_hostname='localhost') as secured:
                assert secured.version() == 'TLSv1.2'
    context.minimum_version = ssl.TLSVersion.TLSv1_1
    context.maximum_version = ssl.TLSVersion.TLSv1_1
    context.set_ciphers('DEFAULT:@SECLEVEL=0')
    for port in (server.https, server.bolt):
        with socket.create_connection(('localhost', port), timeout=wait_limit.request(at_least=5)) as connection:
            try:
                context.wrap_socket(connection, server_hostname='localhost')
            except ssl.SSLError as error:
                assert error.reason == 'TLSV1_ALERT_PROTOCOL_VERSION', error
            else:
                raise AssertionError('Obsolete TLSv1.1 unexpectedly negotiated')
    return 'TLSv1.2 negotiated; server rejected TLSv1.1 on HTTPS and Bolt'


def packaged_checks(form, image, work):
    probes = EvidenceProbes(form)
    certificates = Certificates(work / (form + '-ca'))
    rogue = Certificates(work / (form + '-rogue'))
    good, key, initial_leaf = certificates.issue('initial')
    active = work / (form + '-active')
    install_certificate(active, good, key)
    server = TlsServer(form, image, certificates, active)
    try:
        server.start()
        probes.run('artifact-identity', lambda: artifact_identity(server))
        probes.run('certificate-identity', lambda: certificate_identity(server, initial_leaf))
        probes.run('tls-version-floor', lambda: protocol_versions(server))
        probes.run('connector-inventory', lambda: connector_inventory(server))
        probes.run('https-authenticated-routes', lambda: https_queries(server))
        probes.run('bolt-authenticated-tls', lambda: bolt_probe(server))
        probes.run('bolt-client-routing-tls', lambda: bolt_probe(server, mode='routing'))
        probes.run('https-untrusted-ca', lambda: https_rejection(server, ca=rogue.root))
        probes.run('https-hostname', lambda: https_rejection(server, hostname='127.0.0.1'))
        probes.run('bolt-untrusted-ca', lambda: bolt_probe(server, ca=rogue.root, expected=False, certificate_error=True))
        probes.run('bolt-hostname', lambda: bolt_probe(server, hostname='127.0.0.1', expected=False, certificate_error=True))
        probes.run('http-closed', lambda: http_closed(server))
        probes.run('routing-listener-closed', lambda: routing_listener_closed(server))
        probes.run('https-credential-case', lambda: https_credential_case(server))
        probes.run('bolt-plaintext', lambda: bolt_probe(server, mode='plaintext', expected=False))
        probes.run('runtime-policy-frozen', lambda: runtime_policy_frozen(server))
        probes.run('outbound-private-addresses-refused', lambda: outbound_private_refused(server))
        probes.run('file-import-link-confined', lambda: file_import_link_confined(server))
        probes.run('password-reset-requires-change', lambda: password_reset_requires_change(server))
        rotated, rotated_key, rotated_leaf = certificates.issue('rotated')
        assert good.read_bytes() != rotated.read_bytes()
        install_certificate(active, rotated, rotated_key)
        server.restart()
        probes.run('rotated-certificate-identity', lambda: certificate_identity(server, rotated_leaf))
        probes.run('https-certificate-rotation', lambda: https_queries(server))
        probes.run('bolt-certificate-rotation', lambda: bolt_probe(server))
    except Exception as error:
        probes.failures.append(form + ' startup/lifecycle')
        print('FAIL', form, 'startup/lifecycle:', error, flush=True)
    finally:
        server.close()
    probes.run('additional-bolt-listener-refused', lambda: refused_startup(form, image, certificates, active,
               {'server.bolt.additional_listen_addresses': '127.0.0.1:0'},
               'hardened requires server.bolt.additional_listen_addresses to be empty'))
    probes.run('routing-listener-refused', lambda: refused_startup(form, image, certificates, active,
               {'dbms.routing.enabled': 'true'},
               'hardened requires dbms.routing.enabled=false'))
    # The Unix socket of the 5.26 line is an internal setting, which dbms.listConfig does not list: the refusal is
    # its evidence. This line has no fleet discovery listener.
    probes.run('unix-socket-refused', lambda: refused_startup(form, image, certificates, active,
               {'internal.dbms.loopback_enabled': 'true'},
               'hardened requires internal.dbms.loopback_enabled=false'))
    # Neo4j 5.26 has no setting for an authentication-free socket. The name later versions use is refused as an
    # unknown setting by Neo4j's strict validation, in the profile and outside it.
    undeclared = 'No declared setting with name: server.bolt.unix_socket_auth'
    socket_authentication_off = {'server.bolt.unix_socket_auth': 'false'}
    probes.run('unix-socket-authentication-off-refused', lambda: refused_startup(
               form, image, certificates, active, {}, undeclared, unknown=socket_authentication_off))
    probes.run('unix-socket-authentication-off-unknown-setting', lambda: refused_startup(
               form, image, certificates, active, {'dbms.security.hardened': 'false'}, undeclared,
               unknown=socket_authentication_off))
    probes.run('prometheus-remote-refused', lambda: refused_startup(form, image, certificates, active,
               {'server.metrics.prometheus.enabled': 'true', 'server.metrics.prometheus.endpoint': '0.0.0.0:0'},
               'hardened requires server.metrics.prometheus.endpoint'))
    probes.run('graphite-remote-refused', lambda: refused_startup(form, image, certificates, active,
               {'server.metrics.graphite.enabled': 'true', 'server.metrics.graphite.server': '0.0.0.0:2003'},
               'hardened requires server.metrics.graphite.server'))
    # Early raw query entries carry query text with its passwords before parsing; protocol logging is an internal
    # diagnostic whose raw mode builds each payload's byte dump in memory (DozerDB omits message contents and byte
    # dumps from its entries); protocol capture writes each connection's network bytes ahead of TLS, readable when the
    # connection is unencrypted.
    probes.run('early-raw-query-logging-refused', lambda: refused_startup(form, image, certificates, active,
               {'db.logs.query.early_raw_logging_enabled': 'true'},
               'hardened requires db.logs.query.early_raw_logging_enabled=false'))
    probes.run('bolt-protocol-logging-refused', lambda: refused_startup(form, image, certificates, active,
               {'internal.server.bolt.protocol_logging': 'true'},
               'hardened requires internal.server.bolt.protocol_logging=false'))
    probes.run('bolt-protocol-capture-refused', lambda: refused_startup(form, image, certificates, active,
               {'internal.server.bolt.protocol_capture': 'true'},
               'hardened requires internal.server.bolt.protocol_capture=false'))
    probes.run('unmanaged-extension-refused', lambda: refused_startup(form, image, certificates, active,
               {'server.unmanaged_extension_classes': 'org.example.probe=/probe'},
               'hardened requires server.unmanaged_extension_classes to be empty'))
    probes.run('unrestricted-wildcard-refused', lambda: refused_startup(form, image, certificates, active,
               {'dbms.security.procedures.unrestricted': '*'},
               'hardened requires dbms.security.procedures.unrestricted entries to begin with a literal namespace'))
    probes.run('file-import-unconfined-refused', lambda: refused_startup(form, image, certificates, active,
               {'server.directories.import': '/'},
               'hardened requires server.directories.import'))
    # A root inside the configuration directory would expose neo4j.conf and the key passwords it holds.
    probes.run('file-import-inside-configuration-refused', lambda: refused_startup(form, image, certificates, active,
               {'server.directories.import': 'conf'},
               'hardened requires server.directories.import'))
    probes.run('file-import-certificates-refused', lambda: refused_startup(form, image, certificates, active,
               {'server.directories.import': '/tls' if form == 'docker' else str(active)},
               'hardened requires server.directories.import'))
    # The metrics module declares its own directory; in the image the home's metrics/ links to /metrics.
    probes.run('file-import-metrics-refused', lambda: refused_startup(form, image, certificates, active,
               {'server.directories.import': 'metrics'},
               'hardened requires server.directories.import'))
    expired, expired_key, _ = certificates.issue('expired', expired=True)
    install_certificate(active, expired, expired_key)
    probes.run('expired-server-certificate-refused', lambda: refused_startup(form, image, certificates, active,
               {}, 'Expired certificate'))
    for kind in ('incomplete-chain', 'expired'):
        chain, fault_key, leaf = certificates.issue('fault-' + kind, expired=kind == 'expired')
        install_certificate(active, leaf if kind == 'incomplete-chain' else chain, fault_key)
        overrides = {} if kind == 'incomplete-chain' else {
            'dbms.security.hardened': 'false', 'dbms.ssl.policy.bolt.trust_expired': 'true',
            'dbms.ssl.policy.https.trust_expired': 'true'}
        fault = TlsServer(form, image, certificates, active, overrides, fault_certificate=True)
        try:
            fault.start()
            probes.run('https-' + kind, lambda: https_rejection(fault))
            probes.run('bolt-' + kind, lambda: bolt_probe(fault, expected=False, certificate_error=True))
        except Exception as error:
            probes.failures.append(form + ' ' + kind + ' fixture')
            print('FAIL', form, kind, 'fixture:', error, flush=True)
        finally:
            fault.close()
    install_certificate(active, good, key)
    control = TlsServer(form, image, certificates, active)
    try:
        control.start()
        probes.run('final-https-positive-control', lambda: https_queries(control))
        probes.run('final-bolt-positive-control', lambda: bolt_probe(control))
    except Exception as error:
        probes.failures.append(form + ' final positive control')
        print('FAIL', form, 'final positive control:', error, flush=True)
    finally:
        control.close()
    return probes.failures


def identity(image, forms, provider_only):
    """What the run tested, recorded as observed: the source files, the release artifacts, the tools and, with the
    docker form, the image."""
    source_files = subprocess.check_output(['git', 'ls-files', '--cached', '--others', '--exclude-standard', '-z'],
                                           cwd=smoke.ROOT).decode().split('\0')
    source_hashes = {name: hashlib.sha256((smoke.ROOT / name).read_bytes()).hexdigest()
                     for name in source_files if name and (smoke.ROOT / name).is_file()
                     and not (smoke.ROOT / name).is_symlink()}
    artifacts = {path.name: hashlib.sha256(path.read_bytes()).hexdigest()
                 for path in (smoke.ROOT / 'distribution/target').glob('dozerdb-*') if path.is_file()}
    record = {'source_files': source_hashes, 'artifacts': artifacts,
              'source': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=smoke.ROOT, text=True).strip(),
              'platform': platform.platform(), 'python_ssl': ssl.OPENSSL_VERSION,
              'upstream': smoke.CONFIG, 'node': subprocess.check_output(['node', '--version'], text=True).strip(),
              'java': subprocess.run([str(Path(os.environ['JAVA_HOME']) / 'bin/java') if 'JAVA_HOME' in os.environ else 'java', '-version'], capture_output=True, text=True).stderr.strip()}
    if not provider_only and 'docker' in forms:
        record['image'] = json.loads(subprocess.check_output(['docker', 'image', 'inspect', image]))[0]['Id']
    return record


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    subset = parser.add_mutually_exclusive_group()
    subset.add_argument('--provider-only', action='store_true')
    subset.add_argument('--packaged-only', action='store_true')
    parser.add_argument('--image', default=smoke.release_line.default_image(None))
    parser.add_argument('forms', nargs='*', choices=('plugin', 'distribution', 'docker'))
    args = parser.parse_args(argv)
    forms = args.forms or ('plugin', 'distribution', 'docker')
    work = smoke.scratch('secure-connectors-' + uuid.uuid4().hex[:10], mode=0o700)
    probes = EvidenceProbes('provider')
    version = None if args.packaged_only else provider_checks(work, probes)
    if not args.provider_only:
        for form in forms:
            probes.failures.extend(packaged_checks(form, args.image, work))
    evidence = {'scenarios': OBSERVATIONS, 'fixture_tool': version, 'failures': probes.failures,
                **identity(args.image, forms, args.provider_only),
                'cleanup': 'all created servers closed; scratch directories removed when the run passes, kept when '
                           'it fails'}
    written = smoke.evidence_file('secure-connectors-check', work.name)
    written.write_text(json.dumps(evidence, indent=2) + '\n')
    print('EVIDENCE', written)
    # The fixtures and every server's directory go with a passing run; a failed run keeps and names them.
    smoke.release_scratch(not probes.failures)
    print('RESULT ' + ('FAIL' if probes.failures else 'PASS'))
    return bool(probes.failures)


if __name__ == '__main__':
    sys.exit(main())
