# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The fixture's containers write its state as the host user, so the host can read the CA certificate and remove
the state on a Linux Docker engine too (where a container's files belong to the user it runs as). Tested at the
public CLI with a fake Docker process boundary."""
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]

# Records every call with the fixture's user variable, and on start writes what the prepare container writes:
# the CA (its key owner-only), one leaf per service.
DOCKER = '''#!PYTHON
import json, os, pathlib, sys
args = sys.argv[1:]
root = pathlib.Path(os.environ['DOCKER_FAULT_STATE'])
fault = os.environ.get('DOCKER_FAULT', '')
with (root / 'calls.jsonl').open('a') as calls:
    calls.write(json.dumps({'args': args, 'OIDC_USER': os.environ.get('OIDC_USER')}) + '\\n')
image, helper = root / 'image.json', root / 'helper.json'
if args[:2] == ['image', 'inspect']:
    if args[2] == 'fixture-test-image': print(json.dumps([{'Architecture': 'arm64', 'Id': 'sha256:database'}]))
    elif image.exists(): print('[' + image.read_text() + ']')
    else: sys.exit(1)
elif args[0] == 'build':
    owner = args[args.index('--label') + 1].split('=', 1)[1]
    image.write_text(json.dumps({'Id': 'sha256:runner', 'Config': {'Labels': {'org.dozerdb.oidc.owner': owner}}}))
elif args[:2] == ['image', 'ls']:
    if image.exists(): print('sha256:runner')
elif args[:2] == ['image', 'rm']: image.unlink()
elif args[0] == 'create':
    labels = dict(args[i + 1].split('=', 1) for i, value in enumerate(args) if value == '--label')
    state = args[args.index('--volume') + 1].rsplit(':/state', 1)[0]
    helper.write_text(json.dumps({'Config': {'Labels': labels}, 'state': state}))
    print('helper')
elif args[0] == 'start':
    tls = pathlib.Path(json.loads(helper.read_text())['state']) / 'tls'
    tls.mkdir(mode=0o700)
    for name in ('root.key', 'root.crt', 'root.srl'):
        (tls / name).write_text('fake')
    (tls / 'root.key').chmod(0o600)
    for service in ('idp', 'db'):
        (tls / service).mkdir()
        (tls / service / 'private.key').write_text('fake')
        (tls / service / 'public.crt').write_text('fake')
    (tls / 'root.crt').chmod(0 if fault == 'unreadable-ca' else 0o644)
elif args[:2] == ['container', 'rm']: helper.unlink()
elif args[0] == 'compose':
    # Setup ends at the start of the services; teardown's compose down passes.
    if 'up' in args: sys.exit(1)
elif args[0] not in ('ps', 'volume', 'network'):
    raise AssertionError(args)
'''


class HostFilesTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='oidc-host-files-')
        self.addCleanup(self.temp.cleanup)
        self.parent = Path(self.temp.name)
        self.state = self.parent / 'fixture'
        docker = self.parent / 'docker'
        docker.write_text(DOCKER.replace('PYTHON', sys.executable, 1))
        docker.chmod(0o700)
        self.env = dict(os.environ, PATH=str(self.parent) + os.pathsep + os.environ['PATH'],
                        DOCKER_FAULT_STATE=str(self.parent))
        self.env.pop('OIDC_USER', None)
        self.host_user = f'{os.getuid()}:{os.getgid()}'

    def cli(self, action, fault=''):
        return subprocess.run([sys.executable, ROOT / 'scripts/oidc-fixture.py', action,
                               '--state', self.state, '--image', 'fixture-test-image'],
                              env=dict(self.env, DOCKER_FAULT=fault), capture_output=True, text=True)

    def calls(self):
        return [json.loads(line) for line in (self.parent / 'calls.jsonl').read_text().splitlines()]

    def test_prepare_container_runs_as_the_host_user(self):
        self.assertNotEqual(self.cli('setup').returncode, 0)  # the fake ends setup at the services' start
        create = next(call['args'] for call in self.calls() if call['args'][0] == 'create')
        image = create.index('sha256:runner')
        self.assertIn(['--user', self.host_user], [create[i:i + 2] for i in range(image)])

    def test_compose_runs_the_fixture_runner_as_the_host_user(self):
        self.assertNotEqual(self.cli('setup').returncode, 0)
        up = next(call for call in self.calls() if call['args'][0] == 'compose' and 'up' in call['args'])
        self.assertEqual(up['OIDC_USER'], self.host_user)
        compose = (ROOT / 'scripts/stack/compose.yaml').read_text()
        runner = re.search(r'\n  fixture-runner:\n((?:    .*\n|\n)+)', compose).group(1)
        self.assertRegex(runner, r'\n    user: "?\$\{OIDC_USER[:?-]')

    def test_teardown_removes_everything_prepare_wrote(self):
        self.assertNotEqual(self.cli('setup').returncode, 0)
        self.assertTrue((self.state / 'tls/db/private.key').exists())
        removed = self.cli('teardown')
        self.assertEqual(removed.returncode, 0, removed.stdout)
        self.assertFalse(self.state.exists())
        self.assertTrue((self.parent / 'fixture-ca.crt').is_file())

    @unittest.skipIf(os.getuid() == 0, 'root reads a file of any mode')
    def test_an_unreadable_ca_certificate_fails_setup_clearly(self):
        failed = self.cli('setup', 'unreadable-ca')
        self.assertNotEqual(failed.returncode, 0)
        self.assertIn('RESULT FAIL (RuntimeError: ', failed.stdout)
        self.assertIn('tls/root.crt', failed.stdout)
        self.assertIn('not readable by the host user', failed.stdout)
        # The services never start on a state the host cannot use.
        self.assertFalse(any(call['args'][0] == 'compose' and 'up' in call['args'] for call in self.calls()))
        (self.state / 'tls/root.crt').chmod(0o644)
        removed = self.cli('teardown')
        self.assertEqual(removed.returncode, 0, removed.stdout)
        self.assertFalse(self.state.exists())


if __name__ == '__main__':
    unittest.main()
