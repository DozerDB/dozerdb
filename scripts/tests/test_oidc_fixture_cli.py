# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""Fault injection at the public CLI and external Docker process boundary."""
import json
import os
import signal
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest

ROOT = Path(__file__).resolve().parents[2]

# A deterministic Docker boundary: never substitutes fixture internals.
DOCKER = '''#!{python}
import json, os, pathlib, sys, time
args = sys.argv[1:]
root = pathlib.Path(os.environ['DOCKER_FAULT_STATE'])
fault = os.environ.get('DOCKER_FAULT', '')
image = root / 'image.json'
helper = root / 'helper.json'
if args[:2] == ['image', 'inspect']:
    if args[2] == 'fixture-test-image':
        if fault == 'inspect': sys.exit(1)
        print(json.dumps([{{'Architecture': 'arm64', 'Id': 'sha256:database'}}]))
    elif image.exists(): print('[' + image.read_text() + ']')
    else: sys.exit(1)
elif args[0] == 'build':
    if fault == 'build': sys.exit(1)
    owner = args[args.index('--label') + 1].split('=', 1)[1]
    image.write_text(json.dumps({{'Id': 'sha256:runner', 'Config': {{'Labels': {{'org.dozerdb.oidc.owner': owner}}}}}}))
    if fault == 'after-build': sys.exit(1)
elif args[:2] == ['image', 'ls']:
    if image.exists(): print('sha256:runner')
elif args[:2] == ['image', 'rm']: image.unlink()
elif args[0] in ('run', 'create'):
    if fault != 'prepare-interrupt': sys.exit(1)
    labels = dict(args[i + 1].split('=', 1) for i, value in enumerate(args) if value == '--label')
    helper.write_text(json.dumps({{'Config': {{'Labels': labels}}}}))
    if args[0] == 'run': time.sleep(300)
    else: print('helper')
elif args[0] == 'start':
    (root / 'attached').touch()
    time.sleep(300)
elif args[0] == 'ps':
    if fault == 'ownership-list': sys.exit(1)
    if helper.exists():
        labels = json.loads(helper.read_text())['Config']['Labels']
        if args[-1].removeprefix('label=').split('=', 1)[1] == labels.get('com.docker.compose.project'): print('helper')
elif args[:2] == ['container', 'inspect']:
    calls = root / 'inspect-calls'
    calls.write_text(str(int(calls.read_text()) + 1 if calls.exists() else 1))
    # A --rm runner ends and is removed after it was listed.
    if fault == 'vanish-at-inspect-' + calls.read_text():
        helper.unlink(); (root / 'vanished').touch(); sys.exit(1)
    print('[' + helper.read_text() + ']')
elif args[:2] == ['container', 'rm']:
    helper.unlink()
    if fault == 'vanish-at-rm': (root / 'vanished').touch(); sys.exit(1)
elif args[0] not in ('ps', 'volume', 'network', 'compose'):
    raise AssertionError(args)
'''


class FixtureFailureCliTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='oidc-cli-test-')
        self.addCleanup(self.temp.cleanup)
        self.parent = Path(self.temp.name)
        self.state = self.parent / 'fixture'
        docker = self.parent / 'docker'
        docker.write_text(DOCKER.format(python=sys.executable))
        docker.chmod(0o700)
        self.env = dict(os.environ, PATH=str(self.parent) + os.pathsep + os.environ['PATH'],
                        DOCKER_FAULT_STATE=str(self.parent))

    def cli(self, action, fault=''):
        return subprocess.run([sys.executable, ROOT / 'scripts/oidc-fixture.py', action,
                               '--state', self.state, '--image', 'fixture-test-image'],
                              env=dict(self.env, DOCKER_FAULT=fault), capture_output=True, text=True)

    def test_failed_build_has_recoverable_teardown(self):
        failed = self.cli('setup', 'build')
        self.assertNotEqual(failed.returncode, 0)
        removed = self.cli('teardown')
        self.assertEqual(removed.returncode, 0, removed.stdout)
        self.assertFalse(self.state.exists())
        evidence = json.loads((self.parent / 'fixture-evidence.json').read_text())
        self.assertEqual(evidence['status'], 'FAIL')
        self.assertTrue(evidence['attemptId'])
        self.assertTrue(evidence['finishedAt'])

    def test_failed_ownership_inspection_replaces_previous_result_before_recovered_teardown(self):
        self.assertNotEqual(self.cli('setup', 'build').returncode, 0)
        evidence_path = self.state / 'evidence.json'
        previous = json.loads(evidence_path.read_text())
        # Retained public evidence is input to the CLI; no provider success is claimed here.
        previous['status'] = 'PASS'
        evidence_path.write_text(json.dumps(previous))
        failed = self.cli('check', 'ownership-list')
        self.assertNotEqual(failed.returncode, 0)
        removed = self.cli('teardown')
        self.assertEqual(removed.returncode, 0, removed.stdout)
        exported = json.loads((self.parent / 'fixture-evidence.json').read_text())
        self.assertEqual(exported['status'], 'FAIL')
        self.assertNotEqual(exported['attemptId'], previous['attemptId'])
        self.assertEqual(exported['action'], 'check')
        self.assertTrue(exported['finishedAt'])
        self.assertEqual(exported['attempts'][-1]['attemptId'], previous['attemptId'])

    def test_build_completion_before_id_checkpoint_remains_owned(self):
        self.assertNotEqual(self.cli('setup', 'after-build').returncode, 0)
        removed = self.cli('teardown')
        self.assertEqual(removed.returncode, 0, removed.stdout)
        self.assertFalse(self.state.exists())
        self.assertFalse((self.parent / 'image.json').exists())

    def test_foreign_runner_image_is_never_deleted(self):
        self.assertNotEqual(self.cli('setup', 'after-build').returncode, 0)
        image = self.parent / 'image.json'
        foreign = json.loads(image.read_text())
        foreign['Config']['Labels']['org.dozerdb.oidc.owner'] = 'foreign-owner'
        image.write_text(json.dumps(foreign))
        self.assertNotEqual(self.cli('teardown').returncode, 0)
        self.assertTrue(image.exists())
        self.assertTrue(self.state.exists())

    def test_preflight_failure_leaves_no_private_directory(self):
        self.assertNotEqual(self.cli('setup', 'inspect').returncode, 0)
        self.assertFalse(self.state.exists(), 'preflight left an unrecoverable directory')

    def test_interrupted_preparation_is_stopped_before_private_state_is_erased(self):
        helper, returncode = self.interrupt_setup_during_preparation()
        self.assertNotEqual(returncode, 0)
        owned = helper.read_text()
        foreign = json.loads(owned)
        foreign['Config']['Labels']['org.dozerdb.oidc.owner'] = 'foreign-owner'
        helper.write_text(json.dumps(foreign))
        refused = self.cli('teardown')
        self.assertNotEqual(refused.returncode, 0)
        self.assertTrue(helper.exists())
        self.assertTrue(self.state.exists())
        helper.write_text(owned)
        removed = self.cli('teardown')
        self.assertEqual(removed.returncode, 0, removed.stdout)
        self.assertFalse((self.parent / 'helper.json').exists(), 'preparation still owns a mounted private directory')
        self.assertFalse(self.state.exists())

    def interrupt_setup_during_preparation(self):
        """Start setup, interrupt it once its helper container exists, and wait for it to end. Returns the fake
        container's file and the exit code of setup."""
        process = subprocess.Popen([sys.executable, ROOT / 'scripts/oidc-fixture.py', 'setup',
                                    '--state', self.state, '--image', 'fixture-test-image'],
                                   env=dict(self.env, DOCKER_FAULT='prepare-interrupt'),
                                   stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        try:
            helper = self.parent / 'helper.json'
            deadline = time.monotonic() + 10
            while not helper.exists():
                self.assertIsNone(process.poll(), 'setup ended before preparation')
                self.assertLess(time.monotonic(), deadline)
                time.sleep(0.02)
            time.sleep(0.1)
            process.send_signal(signal.SIGINT)
            process.communicate(timeout=10)
        finally:
            if process.poll() is None:
                process.kill()
                process.communicate()
        return helper, process.returncode

    def leave_a_runner(self):
        """Interrupt setup during preparation and label its helper container as a lane's runner, as a killed lane
        leaves one in the Docker daemon. Returns the fake container's file."""
        helper, _ = self.interrupt_setup_during_preparation()
        runner = json.loads(helper.read_text())
        runner['Config']['Labels']['com.docker.compose.service'] = 'fixture-runner'
        helper.write_text(json.dumps(runner))
        return helper

    def test_a_runner_left_by_a_killed_lane_is_removed_at_teardown_only_when_owned(self):
        """A lane's runner container outlives a killed CLI in the Docker daemon. Teardown removes it as it removes a
        preparation helper, after the same ownership check; another fixture's runner is refused and left alone."""
        helper = self.leave_a_runner()
        runner = json.loads(helper.read_text())
        owner = runner['Config']['Labels']['org.dozerdb.oidc.owner']
        runner['Config']['Labels']['org.dozerdb.oidc.owner'] = 'foreign-owner'
        helper.write_text(json.dumps(runner))
        refused = self.cli('teardown')
        self.assertNotEqual(refused.returncode, 0)
        self.assertTrue(helper.exists(), "another fixture's runner was removed")
        self.assertTrue(self.state.exists())
        runner['Config']['Labels']['org.dozerdb.oidc.owner'] = owner
        helper.write_text(json.dumps(runner))
        removed = self.cli('teardown')
        self.assertEqual(removed.returncode, 0, removed.stdout)
        self.assertFalse(helper.exists(), 'the owned runner was left running')
        self.assertFalse(self.state.exists())

    def test_a_runner_that_ends_while_teardown_removes_it_does_not_fail_teardown(self):
        """A runner started with --rm can end and be removed by Docker after teardown listed it: before the
        ownership check's inspect, before the removal's inspect, or between that inspect and the removal."""
        for fault in ('vanish-at-inspect-1', 'vanish-at-inspect-2', 'vanish-at-rm'):
            with self.subTest(fault=fault):
                helper = self.leave_a_runner()
                for marker in ('inspect-calls', 'vanished'):
                    (self.parent / marker).unlink(missing_ok=True)
                removed = self.cli('teardown', fault)
                self.assertTrue((self.parent / 'vanished').exists(), 'the runner did not end at that call')
                self.assertEqual(removed.returncode, 0, removed.stdout)
                self.assertFalse(helper.exists())
                self.assertFalse(self.state.exists())


class ValidateTest(unittest.TestCase):
    """validate runs every fixture lane of the gate, judged as the gate judges it: a skipped probe fails a lane."""

    def setUp(self):
        import contextlib
        import importlib.util
        import io
        from unittest import mock
        sys.path.insert(0, str(ROOT / 'scripts'))
        import release_checks
        spec = importlib.util.spec_from_file_location('oidc_fixture_cli', ROOT / 'scripts/oidc-fixture.py')
        self.cli = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.cli)

        def lane(name, output, fixture=True):
            return release_checks.Check(name, name, lambda c: [sys.executable, '-c', f'print({output!r})'], True, 30,
                                        stack=True, security=True, fixture=fixture)
        checks = (lane('passing', 'PASS a scenario\nRESULT PASS'),
                  lane('skipping', 'PASS a scenario\nSKIP form probe: not selected\nRESULT PASS'),
                  lane('not-a-lane', 'RESULT FAIL (never run)', fixture=False))
        self.out = io.StringIO()
        with mock.patch.object(release_checks, 'CHECKS', checks), contextlib.redirect_stdout(self.out):
            self.failures = self.cli.validate(Path('/nonexistent-state'))

    def test_every_fixture_lane_runs_and_a_skipped_probe_fails_its_lane(self):
        self.assertEqual(self.failures, ['skipping'])
        lines = [line for line in self.out.getvalue().splitlines() if line.startswith('LANE ')]
        self.assertEqual(lines, ['LANE PASS passing', 'LANE FAIL skipping: 1 skipped probe counts as a failure in a '
                                                       'security row: form probe'])
        self.assertNotIn('not-a-lane', self.out.getvalue())


if __name__ == '__main__':
    unittest.main()
