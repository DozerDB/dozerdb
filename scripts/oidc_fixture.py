# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""Run-owned fixture state for the release gate's existing Compose stack.

Only this module creates secrets. Evidence contains public metadata and scenario
names; raw provider/container/browser output is deliberately not exported.
"""
from contextlib import contextmanager
from datetime import datetime, timezone
import hashlib
import json
import os
import re
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
import uuid

import host_ports
import wait_limit

ROOT = Path(__file__).resolve().parents[1]
STACK = ROOT / 'scripts/stack/compose.yaml'
RUNNER = ROOT / 'scripts/stack/oidc-runner'
# Three bounds that are not the shared wait limit (scripts/wait_limit.py); each keeps its value for its reason.
# Not a wait limit: the runner image build, a whole docker build with its base-image pulls, 7.5 times the wait limit;
# the fixture row's time limit in the release gate lies above it.
RUNNER_BUILD_LIMIT = 900
# Not a wait limit: the preparation helper's bound, the fixture's own limit, which
# scripts/oidc-fixture-failure-check.py asserts without shortening it.
PREPARE_LIMIT = 120
# Not a wait limit: one probe or Compose command of the fixture, the documented default and upper bound of
# scripts/oidc-fixture.py --probe-timeout.
PROBE_LIMIT = 900
KEYCLOAK = 'quay.io/keycloak/keycloak:26.8.2@sha256:723b1d6e254c0fc96d5cffec860c7e0744d6a3277822b865bb538cf891575e41'
CONFIG_DIGESTS = {'arm64': 'sha256:b37787741795fb9a1fa122feb0c8108a47c7257e2af4bc49444bd4668df55b0c',
                  'amd64': 'sha256:909341c6881cbf498410217bfafa3fc70b37a653dc5588befc7737ceb61974a4'}

PLATFORMS = {'arm64': 'sha256:22f1cf60e26bed1808e45b838ddeac962075818fe97e0858b542308d2b91e83e',
             'amd64': 'sha256:c126f032d43b941ed7c5ccca7d6571596d8eab84d748afd7c86989e48ef07b8f'}


class PortTaken(RuntimeError, host_ports.PortInUse):
    """A Docker command failed because a host port of the fixture was taken."""


def command(args, **kwargs):
    result = subprocess.run([str(a) for a in args], capture_output=True, text=True, **kwargs)
    if result.returncode:
        # Subprocess output can contain credentials or authorization codes.
        safe = [line for line in (result.stdout + result.stderr).splitlines()
                if line.startswith(('PASS ', 'RESULT FAIL ('))]
        detail = '; '.join(safe) or 'raw output withheld'
        # Only whether a host port was taken is read from the withheld output.
        error = PortTaken if host_ports.in_use(result.stderr) else RuntimeError
        raise error(f'{Path(str(args[0])).name} {args[1]} failed (exit {result.returncode}); {detail}')
    return result.stdout


def host_user():
    """The host's user and group IDs, as `docker run --user` takes them. Every fixture container that writes into the
    bind-mounted state runs as this user: a Linux engine leaves a container's files to the user it runs as (root by
    default), and the host must read the CA certificate and remove the state at teardown. Docker Desktop maps such
    writes to the host user either way."""
    return f'{os.getuid()}:{os.getgid()}'


def require_host_readable(path, directory):
    """Fail clearly, before anything uses it, when a fixture file the host reads is not readable by the host user."""
    if not os.access(path, os.R_OK):
        raise RuntimeError(f'Fixture file {path.relative_to(directory)} is not readable by the host user '
                           f'({host_user()}); its container must run as that user')


def write_json(path, value):
    # Readers see the previous complete checkpoint or the next one, never a torn manifest.
    with tempfile.NamedTemporaryFile(mode='w', dir=path.parent, prefix='.' + path.name, delete=False) as stream:
        temporary = Path(stream.name)
        try:
            stream.write(json.dumps(value, indent=2) + '\n')
            stream.flush()
            os.fsync(stream.fileno())
            os.replace(temporary, path)
        finally:
            temporary.unlink(missing_ok=True)


def fingerprint():
    digest = hashlib.sha256()
    for path in sorted([Path(__file__), STACK, ROOT / 'scripts/OidcBoltProbe.java', ROOT / 'scripts/oidc-java-check.py', ROOT / 'scripts/oidc-browser-check.py', ROOT / 'scripts/oidc-http-check.py', ROOT / 'scripts/oidc-lifecycle-check.py', *RUNNER.glob('*')]):
        if path.is_file():
            digest.update(path.name.encode() + b'\0' + path.read_bytes())
    return digest.hexdigest()


def port_configuration(config, idp_port, https_port, bolt_port):
    """The fixture state that names its host ports: the ports, the two origins, and the Browser's redirect URI.
    The issuer origin is the same inside the Compose network and on the host, so each port is both the container's
    and the host's, and is picked before the start."""
    db_origin = f'https://{config["dbHost"]}:{https_port}'
    return {'idpPort': idp_port, 'httpsPort': https_port, 'boltPort': bolt_port,
            'idpOrigin': f'https://{config["idpHost"]}:{idp_port}', 'dbOrigin': db_origin,
            # The redirect URI shape existing Browser single sign-on registrations use.
            'redirect': db_origin + '/browser/?idp_id=oidc-fixture&auth_flow_step=redirect_uri'}


def resource_ids(project, kind):
    args = {'container': ['ps', '-aq'], 'volume': ['volume', 'ls', '-q'], 'network': ['network', 'ls', '-q']}[kind]
    return command(['docker', *args, '--filter', f'label=com.docker.compose.project={project}']).split()


def realm(config):
    """Independently authored test-only realm; no password or implicit grants."""
    audience = {'name': 'database-resource', 'protocol': 'openid-connect', 'protocolMapper': 'oidc-audience-mapper',
                'config': {'included.custom.audience': 'dozerdb', 'access.token.claim': 'true', 'id.token.claim': 'false'}}
    groups = {'name': 'database-groups', 'protocol': 'openid-connect', 'protocolMapper': 'oidc-group-membership-mapper',
              'config': {'claim.name': 'groups', 'full.path': 'true', 'access.token.claim': 'true',
                         'id.token.claim': 'false', 'userinfo.token.claim': 'false'}}
    def client(name, secret=None, database=True):
        browser = secret is None
        return {'clientId': name, 'protocol': 'openid-connect', 'enabled': True,
                'publicClient': browser, 'standardFlowEnabled': browser,
                'implicitFlowEnabled': False, 'directAccessGrantsEnabled': False,
                'serviceAccountsEnabled': not browser, 'fullScopeAllowed': False,
                'defaultClientScopes': ['basic', 'profile'], 'optionalClientScopes': [],
                **({'secret': secret, 'clientAuthenticatorType': 'client-secret'} if secret else {}),
                'redirectUris': [config['redirect']] if browser else [],
                'webOrigins': [config['dbOrigin']] if browser else [],
                'attributes': {'pkce.code.challenge.method': 'S256', 'access.token.signed.response.alg': 'RS256',
                               'access.token.header.type.rfc9068': 'true', 'access.token.lifespan': '120'},
                'protocolMappers': [audience, groups] if database else []}
    users = [{'username': name, 'enabled': name != 'disabled', 'emailVerified': True,
              'firstName': 'Collision' if name in ('same_name_a', 'same_name_b') else name,
              'lastName': 'Fixture', 'email': name + '@example.test',
              'credentials': [{'type': 'password', 'value': config['userPasswords'][name], 'temporary': False}],
              'groups': ['/' + group for group in membership]}
             for name, membership in config['identities'].items()]
    users += [{'username': 'service-account-dozer-service', 'enabled': True,
               'serviceAccountClientId': 'dozer-service', 'groups': ['/db-service']},
              {'username': 'service-account-fixture-operator', 'enabled': True,
               'serviceAccountClientId': 'fixture-operator',
               'clientRoles': {'realm-management': ['realm-admin']}}]
    operator = client('fixture-operator', config['secrets']['operator'], database=False)
    # The operator is realm-scoped and carries no database audience or group.
    operator['fullScopeAllowed'] = True
    operator['defaultClientScopes'] = ['basic', 'profile', 'roles', 'kc-admin-api']
    operator['attributes']['access.token.header.type.rfc9068'] = 'false'
    return {'realm': 'dozer-fixture', 'enabled': True, 'sslRequired': 'all', 'registrationAllowed': False,
            'resetPasswordAllowed': False, 'rememberMe': False, 'accessTokenLifespan': 120,
            'attributes': {'dozer.fixture.hash': config['fixtureHash']},
            'groups': [{'name': name} for name in ['db-reader', 'db-limited-writer', 'db-admin', 'db-service', 'unmapped']],
            'clients': [client('dozer-browser'), client('dozer-service', config['secrets']['service']), operator],
            'users': users}


class Fixture:
    def __init__(self, directory, allow_changed=False):
        self.directory = Path(directory).resolve()
        self.config = json.loads((self.directory / 'private.json').read_text())
        if self.config.get('schema') != 1 or (not allow_changed and self.config.get('fixtureHash') != fingerprint()):
            raise RuntimeError('Unknown or changed fixture state; use the matching checkout for teardown')
        if self.config.get('directory') != str(self.directory):
            raise RuntimeError('Fixture state was moved; refusing retained state')
        if not re.fullmatch(r'dozerdb-gate-[a-z0-9-]+', self.config['project']) or not re.fullmatch(r'[a-f0-9]{48}', self.config['owner']):
            raise RuntimeError('Unknown fixture project')

    @classmethod
    def create(cls, directory, image, project=None):
        directory = Path(directory).resolve()
        # Complete fallible preflight before creating any private state.
        if directory.exists():
            raise RuntimeError('Fixture directory already exists; refusing retained state')
        shared = project is not None
        project = project or 'dozerdb-gate-oidc-' + uuid.uuid4().hex[:12]
        if any(resource_ids(project, kind) for kind in ('container', 'volume', 'network')):
            raise RuntimeError('Project already exists; refusing unknown retained Docker state')
        image_info = json.loads(command(['docker', 'image', 'inspect', image]))[0]
        arch = image_info['Architecture']
        if arch not in PLATFORMS:
            raise RuntimeError('Unsupported fixture platform')
        token = uuid.uuid4().hex[:12]
        idp_host, db_host = f'idp.{token}.test', f'db.{token}.test'
        identities = {'external_admin': ['db-admin'], 'external_reader': ['db-reader'],
                      'external_writer': ['db-limited-writer'], 'disabled': ['db-reader'],
                      'unknown_group': ['unmapped'], 'no_group': [],
                      'conflicting': ['db-reader', 'db-limited-writer'],
                      'same_name_a': ['db-reader'], 'same_name_b': ['db-limited-writer'],
                      'native_reader': ['db-limited-writer'],
                      # Changed and restored by the lifecycle lane only.
                      'lifecycle_group': ['db-reader'], 'lifecycle_disabled': ['db-reader'],
                      'lifecycle_logout': ['db-reader']}
        cfg = {'schema': 1, 'directory': str(directory), 'fixtureHash': fingerprint(), 'project': project,
               'owner': secrets.token_hex(24), 'shared': shared, 'source': command(['git', '-C', ROOT, 'rev-parse', 'HEAD']).strip(),
               'image': image_info['Id'], 'platform': 'linux/' + arch, 'keycloakPlatform': PLATFORMS[arch],
               'idpHost': idp_host, 'dbHost': db_host,
               'identities': identities, 'userPasswords': {name: secrets.token_urlsafe(24) for name in identities},
               'secrets': {key: secrets.token_urlsafe(32) for key in ('service', 'operator')},
               'native': {key: secrets.token_urlsafe(24) for key in ('admin', 'native_reader', 'native_writer')}}
        cfg.update(port_configuration(cfg, *sorted(host_ports.pick(3))))
        # A per-run tag retains containerd's immutable index even when another run builds identical sources.
        cfg['runnerTag'] = 'dozerdb-oidc-runner:' + cfg['fixtureHash'][:16] + '-' + token
        cfg['runner'] = cfg['runnerTag']
        cfg['phase'] = 'building-runner'
        # Exclusive creation and an atomic first checkpoint precede secret-bearing artifacts.
        directory.mkdir(mode=0o700, parents=False, exist_ok=False)
        try:
            write_json(directory / 'private.json', cfg)
        except BaseException:
            directory.rmdir()  # Only our empty directory; never recursively remove unknown state.
            raise
        (directory / 'import').mkdir(mode=0o700)
        write_json(directory / 'import/dozer-fixture-realm.json', realm(cfg))
        cfg['importHash'] = hashlib.sha256((directory / 'import/dozer-fixture-realm.json').read_bytes()).hexdigest()
        write_json(directory / 'private.json', cfg)
        fixture = cls(directory)
        with fixture.attempt('prepare'):
            command(['docker', 'build', '--quiet', '--platform', cfg['platform'], '--label', 'org.dozerdb.oidc.owner=' + cfg['owner'], '--tag', cfg['runner'], RUNNER], timeout=RUNNER_BUILD_LIMIT)
            runner_info = json.loads(command(['docker', 'image', 'inspect', cfg['runner']]))[0]
            cfg['runner'] = runner_info['Id']
            cfg['phase'] = 'preparing-trust'
            write_json(directory / 'private.json', cfg)
            fixture.config = cfg
            # Persist a deterministic name before creation; labels identify even a create/attach interruption.
            helper = cfg['project'] + '-prepare'
            command(['docker', 'create', '--name', helper, '--network', 'none',
                     '--label', 'com.docker.compose.project=' + cfg['project'],
                     '--label', 'com.docker.compose.service=fixture-prepare',
                     '--label', 'org.dozerdb.oidc.owner=' + cfg['owner'],
                     '--user', host_user(),
                     '--volume', f'{directory}:/state', cfg['runner'], 'node', '/runner/prepare.mjs'])
            command(['docker', 'start', '--attach', helper], timeout=PREPARE_LIMIT)
            command(['docker', 'container', 'rm', helper])
            require_host_readable(directory / 'tls/root.crt', directory)
            cfg['phase'] = 'prepared'
            write_json(directory / 'private.json', cfg)
            fixture.write_host_curl()
        return fixture

    def write_host_curl(self):
        # One host curl configuration maps addresses while preserving canonical SNI and verified hostnames.
        c = self.config
        (self.directory / 'host.curl').write_text(f'cacert = "{self.directory}/tls/root.crt"\n'
            f'resolve = "{c["idpHost"]}:{c["idpPort"]}:127.0.0.1"\nresolve = "{c["dbHost"]}:{c["httpsPort"]}:127.0.0.1"\n')
        (self.directory / 'host.curl').chmod(0o600)

    def up(self):
        """Start Keycloak and the security database; after a start that failed on a taken host port, remove what
        it created of the two services (their containers and the fixture's own volumes) and raise PortTaken. A
        seeded fixture keeps its containers and volumes: it cannot move (move_ports), and its state is retained."""
        try:
            self.compose('up', '--detach', '--quiet-pull', 'keycloak', 'security-db')
        except PortTaken:
            if (self.directory / 'seeded').exists():
                raise
            self.compose('rm', '--force', '--stop', '--volumes', 'keycloak', 'security-db')
            self.assert_owned()
            for identity in resource_ids(self.config['project'], 'volume'):
                labels = json.loads(command(['docker', 'volume', 'inspect', identity]))[0].get('Labels') or {}
                if labels.get('org.dozerdb.oidc.owner') == self.config['owner']:
                    command(['docker', 'volume', 'rm', identity])
            raise

    def move_ports(self):
        """New host ports for a fixture that has not started yet, and the state that names them: the realm import
        (redirect URI and web origin), its hash, and the host curl configuration."""
        if (self.directory / 'seeded').exists():
            raise RuntimeError('A host port of the seeded fixture is taken; tear it down and set it up again')
        self.config.update(port_configuration(self.config, *sorted(host_ports.pick(3))))
        imported = self.directory / 'import/dozer-fixture-realm.json'
        write_json(imported, realm(self.config))
        imported.chmod(0o644)  # read by Keycloak's user in the container, as prepare.mjs leaves it
        self.config['importHash'] = hashlib.sha256(imported.read_bytes()).hexdigest()
        self.write_host_curl()
        write_json(self.directory / 'private.json', self.config)

    def environment(self):
        c = self.config
        return {'OIDC_STATE': str(self.directory), 'OIDC_OWNER': c['owner'], 'OIDC_IMAGE': c['image'],
                'OIDC_RUNNER_IMAGE': c['runner'],
                'OIDC_KEYCLOAK_IMAGE': KEYCLOAK.split('@')[0] + '@' + c['keycloakPlatform'],
                'OIDC_PLATFORM': c['platform'], 'OIDC_IDP_HOST': c['idpHost'], 'OIDC_DB_HOST': c['dbHost'],
                'OIDC_IDP_PORT': str(c['idpPort']), 'OIDC_HTTPS_PORT': str(c['httpsPort']),
                'OIDC_BOLT_PORT': str(c['boltPort']), 'OIDC_IDP_ORIGIN': c['idpOrigin'],
                'OIDC_NATIVE_PASSWORD': c['native']['admin'], 'OIDC_USER': host_user(),
                # The run's wait limit for the runner's container-side waits (checked here, on the host).
                'OIDC_WAIT_LIMIT_SECONDS': f'{wait_limit.seconds():g}'}

    def compose(self, *args, timeout=PROBE_LIMIT):
        # Defaults satisfy unrelated services when this profile is used on its own.
        env = {'DOZERDB_IMAGE': self.config['image'], 'DOZERDB_PASSWORD': 'unused-fixture-service',
               'DOZERDB_BOLT_PORT': '2', 'STACK_METRICS': '', **os.environ, **self.environment()}
        return command(['docker', 'compose', '-p', self.config['project'], '-f', STACK,
                        '--profile', 'oidc', *args], env=env, timeout=timeout)

    def unless_gone(self, kind, identity, args):
        """Run a Docker command on a listed resource. A runner started with --rm can end and be removed between the
        list and this call: then None is returned. A failure on a resource that is still listed raises."""
        try:
            return command(['docker', *args])
        except RuntimeError:
            if identity not in resource_ids(self.config['project'], kind):
                return None
            raise

    def inspect_if_present(self, kind, identity):
        """The inspection of a listed resource, or None when it is no longer listed."""
        output = self.unless_gone(kind, identity, [kind, 'inspect', identity])
        return None if output is None else json.loads(output)[0]

    def assert_owned(self):
        for kind in ('container', 'volume', 'network'):
            for identity in resource_ids(self.config['project'], kind):
                obj = self.inspect_if_present(kind, identity)
                if obj is None:
                    continue
                labels = obj['Config']['Labels'] if kind == 'container' else obj.get('Labels', {})
                # The network/base gate services are shared with the owning gate. Every fixture service/volume
                # has a second unpredictable ownership label; never accept a different fixture owner.
                owner = labels.get('org.dozerdb.oidc.owner')
                if not self.config['shared'] and owner != self.config['owner']:
                    raise RuntimeError('Unknown retained fixture resource')
                if owner is not None and owner != self.config['owner']:
                    raise RuntimeError('Fixture resource owner mismatch')
                if kind == 'container' and labels.get('com.docker.compose.service') in ('keycloak', 'security-db', 'fixture-runner', 'fixture-prepare') and owner != self.config['owner']:
                    raise RuntimeError('Unknown fixture container')

    def start(self, probe_timeout=PROBE_LIMIT):
        with self.attempt('setup'):
            self.assert_owned()
            self.validate_import()
            host_ports.retry(self.up, self.move_ports)
            identity = self.compose('ps', '--quiet', 'keycloak').strip()
            actual = json.loads(command(['docker', 'inspect', identity]))[0]['Image']
            # Classic engines expose the config ID; containerd exposes the selected manifest ID.
            if actual not in (CONFIG_DIGESTS[self.config['platform'].split('/')[1]], self.config['keycloakPlatform']):
                raise RuntimeError('Keycloak platform image differs from frozen content identity')
            self.await_ready()
            self.host_probe()
            if not (self.directory / 'seeded').exists():
                output = self.probe(seed=True, timeout=probe_timeout)
                (self.directory / 'seeded').write_text(self.config['fixtureHash'])
                return output
            return self.run_probe(timeout=probe_timeout)

    def await_ready(self):
        """Run the runner's readiness probe until it passes, within the wait limit (at least 240 s). A run that fails
        or reaches its own limit (half the wait limit, at least 30 s) is tried again."""
        deadline = wait_limit.deadline(at_least=240)
        while True:
            try:
                self.compose('run', '--rm', '--no-deps', 'fixture-runner', 'node', '/runner/ready.mjs',
                             timeout=wait_limit.request(at_least=30))
                return
            except (RuntimeError, subprocess.TimeoutExpired):
                if time.monotonic() >= deadline:
                    raise RuntimeError('TLS/token/native readiness timed out; raw logs withheld') from None
                time.sleep(2)

    def host_probe(self):
        # No system DNS/keychain edit: curl preserves the issuer hostname/SNI and changes only its address.
        require_host_readable(self.directory / 'tls/root.crt', self.directory)
        result = command(['curl', '--disable', '--config', self.directory / 'host.curl', '--noproxy', '*',
                          '--fail', '--silent', '--show-error',
                          '--max-time', str(round(wait_limit.request(at_least=10))),
                          self.config['idpOrigin'] + '/realms/dozer-fixture/.well-known/openid-configuration'])
        if json.loads(result)['issuer'] != self.config['idpOrigin'] + '/realms/dozer-fixture':
            raise RuntimeError('Host discovery issuer mismatch')

    @contextmanager
    def attempt(self, action):
        path = self.directory / 'evidence.json'
        previous = json.loads(path.read_text()) if path.exists() else {}
        history = previous.pop('attempts', [])
        if previous.get('attemptId'):
            if previous['status'] == 'RUNNING':
                previous['status'] = 'INTERRUPTED'
            history.append(previous)
        write_json(path, {'schema': 2, 'attemptId': uuid.uuid4().hex, 'action': action,
                         'startedAt': datetime.now(timezone.utc).isoformat(), 'status': 'RUNNING',
                         'scenario': action + ' validation', 'results': [], 'attempts': history})
        try:
            yield
        except BaseException as error:
            data = json.loads(path.read_text())
            data['status'] = 'INTERRUPTED' if isinstance(error, (KeyboardInterrupt, SystemExit)) else 'FAIL'
            data['finishedAt'] = datetime.now(timezone.utc).isoformat()
            # Only the exception class, never its message or captured output.
            data.setdefault('diagnostic', {'type': type(error).__name__})
            write_json(path, data)
            raise
        else:
            data = json.loads(path.read_text())
            data.update(status='PASS', finishedAt=datetime.now(timezone.utc).isoformat())
            write_json(path, data)

    def validate_import(self):
        if hashlib.sha256((self.directory / 'import/dozer-fixture-realm.json').read_bytes()).hexdigest() != self.config['importHash']:
            raise RuntimeError('Retained realm import changed; reset the owned fixture')

    def run_probe(self, timeout=PROBE_LIMIT):
        if (self.directory / 'seeded').read_text() != self.config['fixtureHash']:
            raise RuntimeError('Unknown native fixture seed marker')
        self.host_probe()
        return self.probe(timeout=timeout)

    def probe(self, seed=False, timeout=PROBE_LIMIT):
        path = self.directory / 'evidence.json'
        attempt = json.loads(path.read_text())
        attempt_id = attempt['attemptId']
        output_dir = self.directory / 'probes'
        output_dir.mkdir(mode=0o700, exist_ok=True)
        output = output_dir / (attempt_id + '.json')
        name = self.config['project'] + '-probe-' + attempt_id
        try:
            result = self.compose('run', '--no-deps', '--name', name,
                                  '--label', 'org.dozerdb.oidc.attempt=' + attempt_id,
                                  'fixture-runner', 'node', '/runner/probe.mjs',
                                  '--evidence', '/state/probes/' + output.name,
                                  *(['--seed'] if seed else []), timeout=timeout)
            if output.exists():
                require_host_readable(output, self.directory)
            if not output.exists() or json.loads(output.read_text()).get('status') != 'PASS':
                raise RuntimeError('Probe did not finish with passing attempt evidence')
            return result
        finally:
            # Killing an attach client does not stop Docker's daemon process. Validate
            # and remove this attempt's container before publishing any terminal result.
            # Even if Docker is unreachable, a surviving probe can only write its own file.
            pending_error = sys.exception()
            try:
                for identity in resource_ids(self.config['project'], 'container'):
                    obj = json.loads(command(['docker', 'container', 'inspect', identity]))[0]
                    labels = obj['Config']['Labels']
                    if labels.get('org.dozerdb.oidc.attempt') == attempt_id:
                        if (labels.get('org.dozerdb.oidc.owner') != self.config['owner']
                                or labels.get('com.docker.compose.project') != self.config['project']
                                or labels.get('com.docker.compose.service') != 'fixture-runner'):
                            raise RuntimeError('Unknown probe container; refusing cancellation')
                        command(['docker', 'container', 'rm', '--force', identity])
            except BaseException as cancellation_error:
                attempt['cancellation'] = {'status': 'FAIL', 'type': type(cancellation_error).__name__}
                if pending_error is None:
                    raise
            finally:
                if output.exists():
                    checkpoint = json.loads(output.read_text())
                    # Only the controller owns status, timing, identity and history.
                    for key in ('scenario', 'results', 'diagnostic', 'boundary', 'versions', 'negotiatedProtocols'):
                        if key in checkpoint:
                            attempt[key] = checkpoint[key]
                write_json(path, attempt)

    def check(self, probe_timeout=PROBE_LIMIT):
        with self.attempt('check'):
            self.assert_owned()
            self.validate_import()
            return self.run_probe(timeout=probe_timeout)

    def remove_one_off_containers(self):
        """Remove this fixture's preparation helper and runner containers (probes and lanes), after the ownership
        check. Docker's attach client can time out, be interrupted or be killed while the daemon keeps such a
        container alive, and Compose's down leaves a running one-off container in place."""
        self.assert_owned()
        for identity in resource_ids(self.config['project'], 'container'):
            obj = self.inspect_if_present('container', identity)
            if obj is not None and obj['Config']['Labels'].get('com.docker.compose.service') in (
                    'fixture-prepare', 'fixture-runner'):
                self.unless_gone('container', identity, ['container', 'rm', '--force', identity])

    def close(self, whole_project=False):
        # Before Compose cleanup or any erasure of the mounted private state.
        self.remove_one_off_containers()
        if whole_project:
            self.compose('down', '--volumes', '--remove-orphans', '--timeout', '30')
            if any(resource_ids(self.config['project'], kind) for kind in ('container', 'volume', 'network')):
                raise RuntimeError('Fixture teardown left Docker resources')
        # Caller must remove the gate project first; never erase mounted credentials.
        elif any(resource_ids(self.config['project'], kind) for kind in ('container', 'volume', 'network')):
            raise RuntimeError('Remove the owning gate project before deleting fixture secrets')
        # Preserve only the allowlisted evidence and public certificate, outside private state.
        evidence = self.directory / 'evidence.json'
        if evidence.exists():
            data = json.loads(evidence.read_text())
            if data.get('status') == 'RUNNING':
                data.update(status='INTERRUPTED', finishedAt=datetime.now(timezone.utc).isoformat())
            data['cleanup'] = 'owned project containers, volumes and networks removed'
            data.update({key: self.config[key] for key in ('source', 'image', 'platform', 'keycloakPlatform', 'fixtureHash', 'runner')})
            data['keycloakImage'] = KEYCLOAK
            data['keycloakConfig'] = CONFIG_DIGESTS[self.config['platform'].split('/')[1]]
            write_json(self.directory.parent / (self.directory.name + '-evidence.json'), data)
            if (self.directory / 'tls/root.crt').exists():
                shutil.copyfile(self.directory / 'tls/root.crt', self.directory.parent / (self.directory.name + '-ca.crt'))
        tag = self.config.get('runnerTag')
        if tag and command(['docker', 'image', 'ls', '--quiet', '--filter', 'reference=' + tag]).strip():
            info = json.loads(command(['docker', 'image', 'inspect', tag]))[0]
            pending_build = self.config.get('phase') == 'building-runner' and self.config['runner'] == tag
            if (not pending_build and info['Id'] != self.config['runner']) or info['Config']['Labels'].get('org.dozerdb.oidc.owner') != self.config['owner']:
                raise RuntimeError('Runner image ownership changed; refusing image cleanup')
            command(['docker', 'image', 'rm', tag])
        shutil.rmtree(self.directory)
