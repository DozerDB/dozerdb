# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The scratch directories of the release check scripts: removed when the run passes, kept and named when it fails."""
import contextlib
import importlib.util
import io
import os
import pathlib
import sys
import tempfile
import unittest
from unittest import mock

SCRIPTS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
import smoke  # noqa: E402  (the check scripts import this same module)


def load(script):
    spec = importlib.util.spec_from_file_location(script.replace('-', '_').removesuffix('.py'), SCRIPTS / script)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


# Loaded before any test replaces smoke.ROOT: these two read fixtures beside the scripts when they are imported.
FORM_CHECKS = {script: load(script) for script in ('metrics-check.py', 'query-log-check.py')}


class ScratchTests(unittest.TestCase):
    """Every test runs against an empty checkout root, so nothing is created under the real .build."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = pathlib.Path(directory.name).resolve()
        for patch in (mock.patch.object(smoke, 'ROOT', self.root), mock.patch.object(smoke, 'SCRATCH', [])):
            patch.start()
            self.addCleanup(patch.stop)

    def server_directory(self):
        """What a started server leaves: a scratch directory with a log in it, under this test's root whatever
        smoke.ROOT is at the time."""
        work = smoke.scratch('dozer-smoke-test-' + os.urandom(4).hex(), base=self.root / '.build')
        (work / 'console.log').write_text('started\n')
        return work

    def run_main(self, main, *argv):
        """The exit status of a check's main and what it printed."""
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            try:
                status = main(list(argv))
            except Exception as exc:  # smoke.py reports a failure by raising
                status = exc
        return status, out.getvalue()

    def assert_removed(self, work, output):
        self.assertFalse(work.exists(), f'{work} remains after a passing run')
        self.assertNotIn(str(work), output.replace(f'work directory {work}', ''))

    def assert_kept(self, work, output):
        self.assertTrue((work / 'console.log').is_file(), f'{work} was removed although the run failed')
        self.assertIn(f'SCRATCH kept: {work}', output.splitlines())


class ReleaseTests(ScratchTests):
    def test_a_scratch_directory_is_created_under_the_build_directory_and_remembered(self):
        work = smoke.scratch('recovery-1', mode=0o700)
        self.assertEqual(work, self.root / '.build/recovery-1')
        self.assertEqual(work.stat().st_mode & 0o777, 0o700)
        self.assertEqual(smoke.SCRATCH, [work])

    def test_an_evidence_file_is_created_for_its_owner_alone(self):
        path = smoke.evidence_file('recovery-check', 'recovery-1')
        self.assertEqual(path, self.root / '.build/logs/recovery-check/recovery-1.json')
        self.assertEqual(path.stat().st_mode & 0o777, 0o600)
        path.write_text('{}\n')
        self.assertEqual(path.stat().st_mode & 0o777, 0o600)

    def test_a_scratch_directory_can_be_created_under_another_base(self):
        work = smoke.scratch('dozer-smoke-1', base=self.root / 'elsewhere')
        self.assertEqual(work, self.root / 'elsewhere/dozer-smoke-1')
        self.assertTrue(work.is_dir())
        self.assertEqual(smoke.SCRATCH, [work])

    def test_a_passing_run_removes_every_directory_and_says_nothing(self):
        first, second = self.server_directory(), self.server_directory()
        lines = []
        self.assertEqual(smoke.release_scratch(True, say=lines.append), [])
        self.assertFalse(first.exists() or second.exists())
        self.assertEqual(lines, [])
        self.assertEqual(smoke.SCRATCH, [])

    def test_a_failing_run_keeps_every_directory_and_prints_its_path(self):
        first, second = self.server_directory(), self.server_directory()
        lines = []
        self.assertEqual(smoke.release_scratch(False, say=lines.append), [first, second])
        self.assertTrue(first.is_dir() and second.is_dir())
        self.assertEqual(lines, [f'SCRATCH kept: {first}', f'SCRATCH kept: {second}'])

    def test_a_directory_that_cannot_be_removed_is_reported_and_the_others_still_go(self):
        first, second = self.server_directory(), self.server_directory()

        def remove(path):
            if path == first:
                raise PermissionError(13, 'Permission denied', str(path / 'console.log'))
            smoke.shutil.rmtree(path)

        lines = []
        self.assertEqual(smoke.release_scratch(True, remove=remove, say=lines.append), [first])
        self.assertTrue(first.is_dir())
        self.assertFalse(second.exists())
        self.assertEqual(len(lines), 1)
        self.assertTrue(lines[0].startswith(f'WARN scratch directory not removed: {first}: '), lines)
        self.assertIn('Permission denied', lines[0])

    def test_a_directory_already_gone_is_neither_an_error_nor_reported(self):
        work = self.server_directory()
        smoke.shutil.rmtree(work)
        lines = []
        self.assertEqual(smoke.release_scratch(False, say=lines.append), [])
        self.assertEqual(lines, [])

    def test_a_download_in_progress_has_a_name_of_its_process(self):
        (self.root / '.build').mkdir()
        outputs = []

        def run(*args, **kwargs):
            output = pathlib.Path(args[args.index('--output') + 1])
            outputs.append(output)
            output.write_bytes(b'archive')

        with mock.patch.object(smoke, 'run', run):
            dest = smoke.fetch('https://example.test/files/neo4j.tar.gz')
        self.assertEqual(dest, self.root / '.build/neo4j.tar.gz')
        self.assertEqual(dest.read_bytes(), b'archive')
        self.assertEqual(outputs, [self.root / f'.build/neo4j.tar.gz.download-{os.getpid()}'])


class FakeServer:
    """Stands for smoke.Server: a scratch directory, and a start that fails when told to."""
    fail = False
    close_fails = False
    made = []

    def __init__(self, mode, image, *args, **kwargs):
        self.mode, self.id = mode, 'fake'
        self.work = FakeServer.directory()
        FakeServer.made.append(self)

    def start(self):
        if FakeServer.fail:
            raise RuntimeError(f'Server did not become ready; {self.work}')

    def query(self, *args, **kwargs):
        return []

    def close(self):
        if FakeServer.close_fails:
            raise RuntimeError('docker rm failed')


class MainTests(ScratchTests):
    """Each check's main with its servers and probes replaced: the scratch directory goes with a passing run and
    stays, named in the output, with a failing one; the result is the one the probes gave."""

    def setUp(self):
        super().setUp()
        FakeServer.fail = FakeServer.close_fails = False
        FakeServer.made = []
        FakeServer.directory = self.server_directory
        patch = mock.patch.object(smoke, 'Server', FakeServer)
        patch.start()
        self.addCleanup(patch.stop)
        # The docker form's last probe stops its container with docker stop; the fake server has none.
        self.stopped = []
        patch = mock.patch.object(smoke, 'verify_docker_stop', self.stopped.append)
        patch.start()
        self.addCleanup(patch.stop)

    def test_smoke_removes_its_directory_when_it_passes(self):
        with mock.patch.object(smoke, 'verify', lambda server: None):
            status, output = self.run_main(smoke.main, 'docker', '--image', 'dozerdb:test')
        self.assertIsNone(status)
        self.assertEqual(self.stopped, FakeServer.made)
        self.assert_removed(FakeServer.made[0].work, output)

    def test_smoke_keeps_its_directory_and_prints_it_when_it_fails(self):
        FakeServer.fail = True
        status, output = self.run_main(smoke.main, 'docker', '--image', 'dozerdb:test')
        self.assertIsInstance(status, RuntimeError)
        self.assert_kept(FakeServer.made[0].work, output)

    def test_smoke_that_cannot_stop_its_server_fails_and_keeps_its_directory(self):
        FakeServer.close_fails = True
        with mock.patch.object(smoke, 'verify', lambda server: None):
            status, output = self.run_main(smoke.main, 'docker', '--image', 'dozerdb:test')
        self.assertIsInstance(status, RuntimeError)
        self.assert_kept(FakeServer.made[0].work, output)

    def test_smoke_still_passes_when_its_directory_cannot_be_removed(self):
        def refuse(path):
            raise PermissionError(13, 'Permission denied', str(path))

        with mock.patch.object(smoke, 'verify', lambda server: None), mock.patch.object(smoke.shutil, 'rmtree', refuse):
            status, output = self.run_main(smoke.main, 'docker', '--image', 'dozerdb:test')
        self.assertIsNone(status)
        work = FakeServer.made[0].work
        self.assertTrue(work.is_dir())
        self.assertIn(f'WARN scratch directory not removed: {work}: ', output)

    def checks(self, module, failures):
        """Stand-ins for a check's probe functions: each starts a server and reports the given failures."""
        def probe(*args, **kwargs):
            smoke.Server('plugin', None)
            return list(failures)
        return probe

    def recovery(self, failures):
        recovery = load('recovery-check.py')
        with mock.patch.object(recovery, 'recovery_checks', self.checks(recovery, failures)), \
                mock.patch.object(recovery, 'packaging_checks', lambda image, work: []), \
                mock.patch.object(recovery, 'remaining', lambda: {'containers': [], 'volumes': []}), \
                mock.patch.object(recovery, 'identity', lambda image, forms: {}):
            return self.run_main(recovery.main, '--image', 'dozerdb:test', 'plugin')

    def evidence(self, output):
        """The evidence file a check names, which must outlive its scratch directory."""
        path = pathlib.Path(next(line for line in output.splitlines() if line.startswith('EVIDENCE ')).split(' ', 1)[1])
        self.assertTrue(path.is_file(), f'{path} is named but missing')
        return path

    def test_recovery_removes_its_directories_when_it_passes_and_keeps_its_evidence(self):
        status, output = self.recovery([])
        self.assertEqual(status, 0)
        self.assertEqual(output.splitlines()[-1], 'RESULT PASS')
        self.assertEqual(list((self.root / '.build').glob('recovery-*')), [])
        self.assert_removed(FakeServer.made[0].work, output)
        self.assertEqual(self.evidence(output).parent, self.root / '.build/logs/recovery-check')

    def test_the_evidence_of_both_checks_is_readable_by_its_owner_alone(self):
        # Unredacted: it names fixture paths and identities; the release gate copies a redacted version.
        for name, run in (('recovery-check', self.recovery), ('secure-connectors-check', self.secure_connectors)):
            with self.subTest(name):
                status, output = run([])
                evidence = self.evidence(output)
                self.assertEqual(evidence.stat().st_mode & 0o777, 0o600)
                self.assertEqual(evidence.parent.stat().st_mode & 0o777, 0o700)

    def test_recovery_keeps_its_directories_and_prints_them_when_it_fails(self):
        status, output = self.recovery(['plugin backup'])
        self.assertEqual(status, 1)
        self.assertEqual(output.splitlines()[-1], 'RESULT FAIL')
        own = list((self.root / '.build').glob('recovery-*'))
        self.assertEqual(len(own), 1)
        self.assertIn(f'SCRATCH kept: {own[0]}', output.splitlines())
        self.assert_kept(FakeServer.made[0].work, output)
        self.evidence(output)

    def secure_connectors(self, failures):
        check = load('secure-connectors-check.py')
        with mock.patch.object(check, 'provider_checks', lambda work, probes: 'fixture tool'), \
                mock.patch.object(check, 'packaged_checks', self.checks(check, failures)), \
                mock.patch.object(check, 'identity', lambda image, forms, provider_only: {}):
            return self.run_main(check.main, '--image', 'dozerdb:test', 'plugin')

    def test_secure_connectors_removes_its_directories_when_it_passes_and_keeps_its_evidence(self):
        status, output = self.secure_connectors([])
        self.assertEqual(status, 0)
        self.assertEqual(output.splitlines()[-1], 'RESULT PASS')
        self.assertEqual(list((self.root / '.build').glob('secure-connectors-*')), [])
        self.assert_removed(FakeServer.made[0].work, output)
        self.assertEqual(self.evidence(output).parent, self.root / '.build/logs/secure-connectors-check')

    def test_secure_connectors_keeps_its_directories_and_prints_them_when_it_fails(self):
        status, output = self.secure_connectors(['plugin bolt-hostname'])
        self.assertEqual(status, 1)
        self.assertEqual(output.splitlines()[-1], 'RESULT FAIL')
        own = list((self.root / '.build').glob('secure-connectors-*'))
        self.assertEqual(len(own), 1)
        self.assertIn(f'SCRATCH kept: {own[0]}', output.splitlines())
        self.assert_kept(FakeServer.made[0].work, output)
        self.evidence(output)

    def form_check(self, script, failures):
        """A check whose main runs check_form per delivery form."""
        check = FORM_CHECKS[script]
        with mock.patch.object(check, 'check_form', self.checks(check, failures)), \
                mock.patch.object(smoke, 'ROOT', SCRIPTS.parent):  # the fixtures they read; scratch stays below
            return self.run_main(check.main, 'plugin')

    def test_the_form_checks_remove_their_directories_when_they_pass(self):
        for script in ('metrics-check.py', 'query-log-check.py'):
            with self.subTest(script):
                status, output = self.form_check(script, [])
                self.assertEqual(status, 0)
                self.assertEqual(output.splitlines()[-1], 'RESULT PASS')
                self.assert_removed(FakeServer.made[-1].work, output)

    def test_the_form_checks_keep_their_directories_and_print_them_when_they_fail(self):
        for script in ('metrics-check.py', 'query-log-check.py'):
            with self.subTest(script):
                status, output = self.form_check(script, ['plugin start'])
                self.assertEqual(status, 1)
                self.assertEqual(output.splitlines()[-1], 'RESULT FAIL (plugin start)')
                self.assert_kept(FakeServer.made[-1].work, output)

    def docker_plugins(self, failures):
        check = load('docker-plugins.py')
        with mock.patch.object(check, 'run', self.checks(check, failures)):
            return self.run_main(check.main, '--image', 'dozerdb:test')

    def test_docker_plugins_removes_its_directories_when_it_passes(self):
        status, output = self.docker_plugins([])
        self.assertEqual(status, 0)
        self.assertEqual(output.splitlines()[-1], 'RESULT PASS')
        self.assertTrue(FakeServer.made)
        for server in FakeServer.made:
            self.assert_removed(server.work, output)

    def test_docker_plugins_keeps_its_directories_and_prints_them_when_it_fails(self):
        status, output = self.docker_plugins(['apoc: not installed'])
        self.assertEqual(status, 1)
        self.assertTrue(output.splitlines()[-1].startswith('RESULT FAIL ('))
        for server in FakeServer.made:
            self.assert_kept(server.work, output)

    def plugin_authorization(self, scenarios):
        check = load('plugin-authorization-check.py')
        with mock.patch.object(check, 'scenarios', scenarios):
            return self.run_main(check.main, '--image', 'dozerdb:test')

    def test_plugin_authorization_removes_its_directory_when_it_passes(self):
        status, output = self.plugin_authorization(lambda plugins: None)
        self.assertEqual(status, 0)
        self.assertEqual(output.splitlines()[-1], 'RESULT PASS (0 scenarios)')
        self.assert_removed(FakeServer.made[0].work, output)

    def test_plugin_authorization_keeps_its_directory_and_prints_it_when_it_fails(self):
        def refuse(plugins):
            raise AssertionError('a limited user read the catalog')

        status, output = self.plugin_authorization(refuse)
        self.assertEqual(status, 1)
        self.assertEqual(output.splitlines()[-1], 'RESULT FAIL (0 scenarios passed)')
        self.assert_kept(FakeServer.made[0].work, output)


if __name__ == '__main__':
    unittest.main()
