# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""Result lines, report, readiness waits, Compose commands and run orchestration of scripts/release-gate.py."""
import contextlib
import importlib.util
import io
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

SCRIPTS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))  # release-gate.py imports the smoke helper beside it
spec = importlib.util.spec_from_file_location('release_gate', SCRIPTS / 'release-gate.py')
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)
import release_checks  # noqa: E402  (found through the path above)
import release_line  # noqa: E402

class OutcomeTests(unittest.TestCase):
    """A check passes when its exit status is 0 and, for a script that prints one, its last RESULT line agrees."""

    def test_exit_zero_and_result_pass_is_a_pass(self):
        output = 'ok       one\nok       two\nRESULT PASS\n'
        self.assertEqual(gate.outcome(output, 0, result_line=True), gate.Outcome('PASS'))

    def test_the_failing_result_line_is_the_detail(self):
        output = 'MISMATCH expect_fail=True  got_error=False CREATE (:Person)\nRESULT FAIL (1 mismatches)\n'
        self.assertEqual(gate.outcome(output, 1, result_line=True), gate.Outcome('FAIL', 'RESULT FAIL (1 mismatches)'))

    def test_the_last_result_line_counts(self):
        output = 'RESULT FAIL (from an earlier attempt)\nRESULT PASS\n'
        self.assertEqual(gate.outcome(output, 0, result_line=True), gate.Outcome('PASS'))

    def test_a_failing_result_line_fails_even_with_exit_status_zero(self):
        self.assertEqual(gate.outcome('RESULT FAIL (docker csv)\n', 0, result_line=True),
                         gate.Outcome('FAIL', 'RESULT FAIL (docker csv), yet exit status 0'))

    def test_a_non_zero_exit_status_fails_after_result_pass(self):
        self.assertEqual(gate.outcome('RESULT PASS\nTraceback (most recent call last):\nOSError: closed\n', 3,
                                      result_line=True),
                         gate.Outcome('FAIL', 'exit status 3: OSError: closed'))

    def test_a_script_that_promises_a_result_line_and_prints_none_fails(self):
        self.assertEqual(gate.outcome('PASS docker probe\n', 0, result_line=True),
                         gate.Outcome('FAIL', 'exit status 0 without a RESULT line'))

    def test_a_script_without_result_line_passes_on_exit_status_zero(self):
        self.assertEqual(gate.outcome('PASS docker: authentication, queries\n', 0, result_line=False),
                         gate.Outcome('PASS'))

    def test_a_failure_without_result_line_shows_the_last_line_of_output(self):
        output = 'Traceback (most recent call last):\n  File "check-jars.py"\nAssertionError: Notice differs\n\n'
        self.assertEqual(gate.outcome(output, 1, result_line=False),
                         gate.Outcome('FAIL', 'exit status 1: AssertionError: Notice differs'))

    def test_a_failure_without_any_output_says_so(self):
        self.assertEqual(gate.outcome('', 1, result_line=False), gate.Outcome('FAIL', 'exit status 1, no output'))

    def test_a_security_check_that_skips_a_probe_fails_even_with_result_pass(self):
        output = ('PASS docker-packaging image-filesystem: ok\n'
                  'SKIP docker-packaging user-neo4j: not selected with --probe\n'
                  'SKIP docker-packaging root-mode: not selected with --probe\nRESULT PASS\n')
        self.assertEqual(gate.outcome(output, 0, result_line=True, security=True),
                         gate.Outcome('FAIL', '2 skipped probes count as failures in a security row: '
                                              'docker-packaging user-neo4j, docker-packaging root-mode'))

    def test_a_security_check_without_skips_passes(self):
        self.assertEqual(gate.outcome('PASS docker probe: ok\nRESULT PASS\n', 0, result_line=True, security=True),
                         gate.Outcome('PASS'))

    def test_a_check_outside_security_acceptance_may_report_skipped_assertions(self):
        output = 'SKIP     metrics lifecycle (create): no --prometheus given\nRESULT PASS\n'
        self.assertEqual(gate.outcome(output, 0, result_line=True), gate.Outcome('PASS'))


class ReportTests(unittest.TestCase):
    """One table of check, result, duration and log path, then one RESULT line."""

    LOGS = gate.ROOT / '.build/logs/release-gate/r1'

    def test_every_check_with_its_result_time_and_log_relative_to_the_repository(self):
        rows = [gate.Row('jars', gate.Outcome('PASS'), 4.2, self.LOGS / 'jars.log'),
                gate.Row('metrics', gate.Outcome('SKIP', 'disabled in release-line.toml')),
                gate.Row('cypher-flow', gate.Outcome('FAIL', 'RESULT FAIL (2 mismatches)'), 35.0,
                         self.LOGS / 'cypher-flow.log')]
        self.assertEqual(gate.report(rows), '\n'.join([
            'CHECK        RESULT   TIME  LOG',
            'jars         PASS       4s  .build/logs/release-gate/r1/jars.log',
            'metrics      SKIP        -  disabled in release-line.toml',
            'cypher-flow  FAIL      35s  .build/logs/release-gate/r1/cypher-flow.log  RESULT FAIL (2 mismatches)',
            'RESULT FAIL (cypher-flow)']))

    def test_skipped_checks_do_not_fail_the_run(self):
        rows = [gate.Row('jars', gate.Outcome('PASS'), 61.6, self.LOGS / 'jars.log'),
                gate.Row('stack-metrics', gate.Outcome('SKIP', 'disabled in release-line.toml'))]
        self.assertEqual(gate.report(rows).splitlines()[-1], 'RESULT PASS')
        self.assertIn('jars           PASS      62s', gate.report(rows))

    def test_every_failed_check_is_named_in_the_result_line(self):
        rows = [gate.Row('stack', gate.Outcome('FAIL', 'DozerDB not ready'), 180, self.LOGS / 'stack.log'),
                gate.Row('browser-flow', gate.Outcome('FAIL', 'not run: the stack is not ready'))]
        self.assertEqual(gate.report(rows).splitlines()[-1], 'RESULT FAIL (stack, browser-flow)')


class FakeClock:
    """A monotonic clock that only moves when the code under test sleeps."""

    def __init__(self):
        self.now = 1000.0
        self.sleeps = []

    def __call__(self):
        return self.now

    def sleep(self, seconds):
        self.sleeps.append(seconds)
        self.now += seconds


class Probe:
    """Fails with the given errors in turn, then answers."""

    def __init__(self, *errors, answer='ready'):
        self.errors = list(errors)
        self.answer = answer
        self.calls = 0

    def __call__(self):
        self.calls += 1
        if self.errors:
            raise self.errors.pop(0)
        return self.answer


class WaitTests(unittest.TestCase):
    """Every wait of the gate is bounded polling: probe, sleep, probe again, until the answer or the deadline."""

    def test_an_answer_on_the_first_probe_returns_at_once(self):
        clock = FakeClock()
        self.assertEqual(gate.wait_until(Probe(), 60, 'DozerDB', clock=clock, sleep=clock.sleep), 'ready')
        self.assertEqual(clock.sleeps, [])

    def test_failed_probes_are_retried_at_the_interval(self):
        clock = FakeClock()
        probe = Probe(ConnectionRefusedError('refused'), AssertionError('target down'))
        self.assertEqual(gate.wait_until(probe, 60, 'Prometheus', clock=clock, sleep=clock.sleep, interval=2), 'ready')
        self.assertEqual((probe.calls, clock.sleeps), (3, [2, 2]))

    def test_the_deadline_raises_naming_what_was_awaited_and_the_last_error(self):
        clock = FakeClock()
        probe = Probe(*[OSError('refused')] * 10, AssertionError('no neo4j.dbms.vm.heap.used yet'))
        with self.assertRaises(gate.NotReady) as raised:
            gate.wait_until(probe, 10, 'Graphite', clock=clock, sleep=clock.sleep, interval=1)
        self.assertEqual(str(raised.exception), 'Graphite not ready after 10 s: no neo4j.dbms.vm.heap.used yet')
        self.assertEqual(probe.calls, 11)

    def test_the_last_sleep_ends_at_the_deadline(self):
        clock = FakeClock()
        with self.assertRaises(gate.NotReady):
            gate.wait_until(Probe(*[OSError('refused')] * 10), 5, 'DozerDB', clock=clock, sleep=clock.sleep, interval=2)
        self.assertEqual(clock.sleeps, [2, 2, 1])

    def test_an_error_without_message_is_named_by_its_type(self):
        clock = FakeClock()
        with self.assertRaises(gate.NotReady) as raised:
            gate.wait_until(Probe(*[ConnectionResetError()] * 5), 2, 'DozerDB', clock=clock, sleep=clock.sleep)
        self.assertEqual(str(raised.exception), 'DozerDB not ready after 2 s: ConnectionResetError')


class FakeDocker:
    """Answers docker's listing commands (ps, volume ls, network ls with a label filter) from (kind, Compose
    project, id) objects."""

    KINDS = {'ps': 'containers', 'volume': 'volumes', 'network': 'networks'}

    def __init__(self, *objects):
        self.objects = objects

    def list_ids(self, command):
        kind = self.KINDS[command[1]]
        labels = [command[i + 1] for i, word in enumerate(command) if word == '--filter']
        return [id for k, project, id in self.objects
                if k == kind and all(label == f'label=com.docker.compose.project={project}' for label in labels)]


class ComposeTests(unittest.TestCase):
    """The stack runs as its own Compose project, named by the run, from the checked-in definition."""

    BOLT = 50102

    def test_the_project_is_named_by_the_run_id(self):
        self.assertEqual(gate.run_id(1793368800.0, 'a1b2c3'), '20261030-140000-a1b2c3')
        self.assertEqual(gate.project_name('20261030-140000-a1b2c3'), 'dozerdb-gate-20261030-140000-a1b2c3')

    def test_commands_name_the_project_and_the_stack_file_and_add_the_metrics_profile_when_on(self):
        stack = str(gate.ROOT / 'scripts/stack/compose.yaml')
        self.assertEqual(gate.compose_command('dozerdb-gate-r1', True, 'up', '--detach'),
                         ['docker', 'compose', '--project-name', 'dozerdb-gate-r1', '--file', stack,
                          '--profile', 'metrics', 'up', '--detach'])
        self.assertEqual(gate.compose_command('dozerdb-gate-r1', False, 'up', '--detach'),
                         ['docker', 'compose', '--project-name', 'dozerdb-gate-r1', '--file', stack, 'up', '--detach'])

    def test_teardown_takes_down_the_run_project_with_its_volumes_and_orphans(self):
        command = gate.compose_command('dozerdb-gate-r1', True, *gate.DOWN)
        self.assertEqual(command[command.index('--project-name') + 1], 'dozerdb-gate-r1')
        self.assertIn('down', command)
        self.assertLessEqual({'--volumes', '--remove-orphans'}, set(command[command.index('down'):]))

    def test_leftovers_are_what_docker_still_lists_of_this_project_by_kind(self):
        docker = FakeDocker(('containers', 'dozerdb-gate-r1', 'c1'), ('volumes', 'dozerdb-gate-r1', 'v1'),
                            ('volumes', 'dozerdb-gate-r1', 'v2'), ('networks', 'dozerdb-gate-r2', 'n9'),
                            ('containers', 'dozerdb-metrics', 'm1'))
        self.assertEqual(gate.leftovers('dozerdb-gate-r1', docker.list_ids), ['containers: c1', 'volumes: v1 v2'])

    def test_a_clean_teardown_leaves_nothing_of_the_project(self):
        docker = FakeDocker(('networks', 'dozerdb-gate-r2', 'n9'))
        self.assertEqual(gate.leftovers('dozerdb-gate-r1', docker.list_ids), [])

    def test_the_environment_carries_the_image_password_and_the_bolt_host_port(self):
        # Docker assigns the other host ports; the gate reads them back once the stack is up.
        self.assertEqual(gate.stack_environment('dozerdb:calendar-local', 'secret', self.BOLT, metrics=True), {
            'DOZERDB_IMAGE': 'dozerdb:calendar-local', 'DOZERDB_PASSWORD': 'secret',
            'DOZERDB_BOLT_PORT': '50102', 'STACK_METRICS': 'on'})

    def test_metrics_off_leaves_the_switch_empty_so_no_metrics_setting_reaches_dozerdb(self):
        # The image's entrypoint writes no setting for an empty NEO4J_* variable.
        environment = gate.stack_environment('dozerdb:calendar-local', 's', self.BOLT, metrics=False)
        self.assertEqual(environment['STACK_METRICS'], '')

    def test_the_stack_definition_uses_exactly_the_variables_the_gate_sets(self):
        text = (gate.ROOT / 'scripts/stack/compose.yaml').read_text()
        used = set(re.findall(r'\$\{([A-Z_]+)', text))
        # The optional OIDC profile supplies its run-owned variables through Fixture.environment.
        base = {name for name in used if not name.startswith('OIDC_')}
        self.assertEqual(base, set(gate.stack_environment('i', 'p', self.BOLT, metrics=True)))


def manifest(security_acceptance=True, **switches):
    """The calendar manifest with every check on, except the switches given (underscores for hyphens)."""
    checks = {name: True for name in release_checks.NAMES}
    checks.update({name.replace('_', '-'): value for name, value in switches.items()})
    return release_line.Manifest('calendar', '2026.10.0', '1.0.0', 'graphstack/dozerdb:2026.10.0-1.0.0', '2026.10',
                                 'dozerdb:calendar-local', '2026.10.0', checks,
                                 security_acceptance=security_acceptance)


class HeaderTests(unittest.TestCase):
    """The gate's first printed line names the release as the server's startup banner does."""

    def test_the_header_names_the_release_from_the_manifest(self):
        line = gate.header('20261106-120000-abcdef', manifest(), 'dozerdb:calendar-local',
                           gate.ROOT / '.build/logs/release-gate/20261106-120000-abcdef')
        self.assertEqual(line, 'Release gate 20261106-120000-abcdef: DozerDB 1.0.0 (Neo4j 2026.10.0), calendar line, '
                               'image dozerdb:calendar-local, logs in .build/logs/release-gate/20261106-120000-abcdef')

    def test_the_release_name_takes_both_halves_verbatim(self):
        variant = release_line.Manifest('lts', '5.26.32', '1.2.0', 'graphstack/dozerdb:5.26.32-1.2.0', '5.26',
                                        'dozerdb:lts-local', '2.13.4', {})
        self.assertEqual(gate.release_name(variant), 'DozerDB 1.2.0 (Neo4j 5.26.32)')


class ImageTests(unittest.TestCase):
    """Which image the gate tests: the line's local build unless told otherwise."""

    def test_the_line_local_image_by_default(self):
        self.assertEqual(gate.image_under_test(manifest(), gate.parse_arguments([]), {}), 'dozerdb:calendar-local')

    def test_the_local_image_the_environment_names_for_this_build(self):
        environ = {'DOZERDB_LOCAL_IMAGE': 'dozerdb:calendar-run-7'}
        self.assertEqual(gate.image_under_test(manifest(), gate.parse_arguments([]), environ),
                         'dozerdb:calendar-run-7')
        named = gate.parse_arguments(['--image', 'dozerdb:other'])
        self.assertEqual(gate.image_under_test(manifest(), named, environ), 'dozerdb:other')

    def test_the_published_image_whatever_the_environment_names(self):
        environ = {'DOZERDB_LOCAL_IMAGE': 'dozerdb:calendar-run-7'}
        self.assertEqual(gate.image_under_test(manifest(), gate.parse_arguments(['--published']), environ),
                         'graphstack/dozerdb:2026.10.0-1.0.0')

    def test_the_published_image_of_the_version_after_the_push(self):
        self.assertEqual(gate.image_under_test(manifest(), gate.parse_arguments(['--published']), {}),
                         'graphstack/dozerdb:2026.10.0-1.0.0')

    def test_any_image_when_named(self):
        arguments = gate.parse_arguments(['--image', 'dozerdb:2026.10.0-1.0.0-local'])
        self.assertEqual(gate.image_under_test(manifest(), arguments, {}), 'dozerdb:2026.10.0-1.0.0-local')

    def test_published_and_a_named_image_exclude_each_other(self):
        with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
            gate.parse_arguments(['--published', '--image', 'dozerdb:calendar-local'])


EXACT = 'sha256:' + 'a' * 64
OTHER = 'sha256:' + 'b' * 64


def lts_manifest():
    return release_line.Manifest('lts', '5.26.32', '1.0.0', 'graphstack/dozerdb:5.26.32-1.0.0', '5.26',
                                 'dozerdb:lts-local', '2.13.14', {name: True for name in release_checks.NAMES})


class FloatingTagTests(unittest.TestCase):
    """--published: the floating tags the push moved resolve, through the registry, to the exact image's digest."""

    def check(self, manifest, registry):
        return gate.floating_tags(manifest.image, manifest.floating_images, registry.get)

    def test_calendar_series_and_latest_with_the_exact_digest_pass(self):
        row = self.check(manifest(), {'graphstack/dozerdb:2026.10.0-1.0.0': EXACT, 'graphstack/dozerdb:2026.10': EXACT,
                                      'graphstack/dozerdb:latest': EXACT})
        self.assertEqual(row.name, 'floating-tags')
        self.assertEqual(row.outcome.status, 'PASS')
        self.assertIn('graphstack/dozerdb:2026.10, graphstack/dozerdb:latest = graphstack/dozerdb:2026.10.0-1.0.0',
                      row.outcome.detail)

    def test_lts_checks_its_series_and_never_latest(self):
        asked = []
        registry = {'graphstack/dozerdb:5.26.32-1.0.0': EXACT, 'graphstack/dozerdb:5.26': EXACT,
                    'graphstack/dozerdb:latest': OTHER}
        row = gate.floating_tags(lts_manifest().image, lts_manifest().floating_images,
                                 lambda tag: asked.append(tag) or registry.get(tag))
        self.assertEqual(row.outcome.status, 'PASS')
        self.assertEqual(asked, ['graphstack/dozerdb:5.26.32-1.0.0', 'graphstack/dozerdb:5.26'])

    def test_a_floating_tag_with_another_digest_fails_naming_it(self):
        row = self.check(manifest(), {'graphstack/dozerdb:2026.10.0-1.0.0': EXACT, 'graphstack/dozerdb:2026.10': EXACT,
                                      'graphstack/dozerdb:latest': OTHER})
        self.assertEqual(row.outcome, gate.Outcome(
            'FAIL', f'graphstack/dozerdb:latest is {OTHER}, not {EXACT} of graphstack/dozerdb:2026.10.0-1.0.0'))

    def test_a_missing_floating_tag_fails_naming_it(self):
        row = self.check(lts_manifest(), {'graphstack/dozerdb:5.26.32-1.0.0': EXACT})
        self.assertEqual(row.outcome, gate.Outcome('FAIL', 'graphstack/dozerdb:5.26 is not in the registry'))

    def test_a_missing_exact_image_fails_naming_it(self):
        row = self.check(manifest(), {'graphstack/dozerdb:2026.10': EXACT, 'graphstack/dozerdb:latest': EXACT})
        self.assertEqual(row.outcome, gate.Outcome('FAIL', 'graphstack/dozerdb:2026.10.0-1.0.0 is not in the registry'))

    def test_an_unreachable_registry_fails_the_row(self):
        def unreachable(tag):
            raise OSError('no route to registry-1.docker.io')
        row = gate.floating_tags(manifest().image, manifest().floating_images, unreachable)
        self.assertEqual(row.outcome.status, 'FAIL')
        self.assertIn('no route to registry-1.docker.io', row.outcome.detail)


class PublishedRunTests(unittest.TestCase):
    """Only --published asks the registry, and its floating-tags row comes first in the table."""

    def run_gate(self, *argv):
        asked = []
        logs = tempfile.TemporaryDirectory()
        self.addCleanup(logs.cleanup)
        stdout = io.StringIO()
        with mock.patch.object(gate, 'checked_manifest', lambda path: manifest()), \
                mock.patch.object(gate, 'LOGS', pathlib.Path(logs.name)), \
                mock.patch.object(gate, 'registry_digest', lambda tag: asked.append(tag) or EXACT), \
                mock.patch.object(gate, 'run_all', lambda *args, **kwargs: [gate.Row('jars', gate.Outcome('PASS'))]), \
                mock.patch.object(gate.signal, 'signal'), contextlib.redirect_stdout(stdout):
            status = gate.main(list(argv))
        return status, asked, stdout.getvalue()

    def test_published_checks_the_floating_tags_first(self):
        status, asked, output = self.run_gate('--published')
        self.assertEqual(status, 0)
        self.assertEqual(asked, ['graphstack/dozerdb:2026.10.0-1.0.0', 'graphstack/dozerdb:2026.10',
                                 'graphstack/dozerdb:latest'])
        table = output[output.index('CHECK'):].splitlines()
        self.assertTrue(table[1].startswith('floating-tags'), table)
        self.assertTrue(table[2].startswith('jars'), table)

    def test_a_run_that_tests_the_image_the_environment_names_says_so(self):
        with mock.patch.dict(gate.os.environ, {'DOZERDB_LOCAL_IMAGE': 'dozerdb:calendar-run-7'}):
            status, asked, output = self.run_gate()
        self.assertEqual(status, 0)
        notes = [line for line in output.splitlines() if line.startswith('NOTE ')]
        self.assertEqual(len(notes), 1, output)
        self.assertIn('dozerdb:calendar-run-7', notes[0])
        self.assertIn('DOZERDB_LOCAL_IMAGE', notes[0])
        self.assertIn('dozerdb:calendar-local', notes[0])  # the manifest's local_image a hand-off gate tests

    def test_a_run_of_the_manifest_s_or_a_named_image_has_no_note(self):
        for argv, environ in (((), {}), (('--image', 'dozerdb:other'), {'DOZERDB_LOCAL_IMAGE': 'dozerdb:x'}),
                              (('--published',), {'DOZERDB_LOCAL_IMAGE': 'dozerdb:x'})):
            with self.subTest(argv=argv), mock.patch.dict(gate.os.environ, environ, clear=False):
                if not environ:
                    gate.os.environ.pop('DOZERDB_LOCAL_IMAGE', None)
                status, asked, output = self.run_gate(*argv)
                self.assertFalse([line for line in output.splitlines() if line.startswith('NOTE ')], output)

    def test_a_local_run_never_asks_the_registry(self):
        status, asked, output = self.run_gate()
        self.assertEqual(status, 0)
        self.assertEqual(asked, [])
        self.assertNotIn('floating-tags', output)


class FakeResponse:
    def __init__(self, body=b'', headers=None):
        self.body, self.headers = body, headers or {}

    def read(self):
        return self.body

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


class RegistryTests(unittest.TestCase):
    """The registry seam: an anonymous pull token, then a HEAD request for the tag's manifest."""

    def registry(self, answer):
        self.requests = []

        def urlopen(request, timeout):
            self.requests.append(request)
            if isinstance(request, str):
                return FakeResponse(b'{"token": "t0k"}')
            return answer(request)
        return urlopen

    def test_the_digest_of_a_tag_is_the_registry_content_digest(self):
        urlopen = self.registry(lambda request: FakeResponse(headers={'Docker-Content-Digest': EXACT}))
        self.assertEqual(gate.registry_digest('graphstack/dozerdb:2026.10', urlopen), EXACT)
        token, head = self.requests
        self.assertIn('scope=repository%3Agraphstack%2Fdozerdb%3Apull', token)
        self.assertEqual(head.get_method(), 'HEAD')
        self.assertEqual(head.full_url, 'https://registry-1.docker.io/v2/graphstack/dozerdb/manifests/2026.10')
        self.assertEqual(head.get_header('Authorization'), 'Bearer t0k')
        self.assertIn('application/vnd.oci.image.index.v1+json', head.get_header('Accept'))

    def test_a_missing_tag_has_no_digest(self):
        def missing(request):
            raise gate.urllib.error.HTTPError(request.full_url, 404, 'Not Found', {}, None)
        self.assertIsNone(gate.registry_digest('graphstack/dozerdb:nope', self.registry(missing)))

    def test_other_registry_errors_are_raised(self):
        def refused(request):
            raise gate.urllib.error.HTTPError(request.full_url, 401, 'Unauthorized', {}, None)
        with self.assertRaises(gate.urllib.error.HTTPError):
            gate.registry_digest('graphstack/dozerdb:latest', self.registry(refused))


@unittest.skipUnless(os.environ.get('DOZERDB_LIVE_REGISTRY'),
                     'opt-in: DOZERDB_LIVE_REGISTRY="<exact image> <floating tag>..." compares them on Docker Hub')
class LiveRegistryTests(unittest.TestCase):
    """The floating-tags row against the live Docker Hub registry, read-only and anonymous. Run with
    DOZERDB_LIVE_REGISTRY="graphstack/dozerdb:2026.10.1.0 graphstack/dozerdb:2026.10 graphstack/dozerdb:latest"."""

    def test_the_floating_tags_have_the_exact_image_digest(self):
        exact, *floating = os.environ['DOZERDB_LIVE_REGISTRY'].split()
        row = gate.floating_tags(exact, floating, gate.registry_digest)
        gate.announce(row)
        self.assertEqual(row.outcome.status, 'PASS', row.outcome.detail)


class FakeStack:
    def __init__(self, metrics, ready=True, leftovers=(), start_error=None, close_error=None):
        self.metrics = metrics
        self.is_ready = ready
        self.leftovers = list(leftovers)
        self.start_error = start_error
        self.close_error = close_error
        self.closed = False
        self.context = release_checks.Context(image='dozerdb:calendar-local', origin='http://127.0.0.1:50101', password='pw',
                                    prometheus_url='http://127.0.0.1:50103' if metrics else None)

    def start(self):
        if self.start_error:
            raise self.start_error
        rows = [gate.Row('stack', gate.Outcome('PASS' if self.is_ready else 'FAIL',
                                                '' if self.is_ready else 'DozerDB not ready after 180 s: refused'))]
        if self.metrics:
            rows.append(gate.Row('stack-metrics', gate.Outcome('PASS')))
        return rows

    def close(self):
        self.closed = True
        if self.close_error:
            raise self.close_error
        return self.leftovers


class Recorder:
    """Runs checks by recording them; a check named in fail fails, one named in interrupt is Ctrl-C."""

    def __init__(self, fail=(), interrupt=(), crash=()):
        self.ran = []
        self.contexts = {}
        self.fail = fail
        self.interrupt = interrupt
        self.crash = crash
        self.stacks = []

    def execute(self, check, context):
        if check.name in self.interrupt:
            raise KeyboardInterrupt
        if check.name in self.crash:
            raise FileNotFoundError(2, 'No such file or directory', 'node')
        self.ran.append(check.name)
        self.contexts[check.name] = context
        return gate.Row(check.name, gate.Outcome('FAIL' if check.name in self.fail else 'PASS'), 1.0)

    def stack_opener(self, ready=True, leftovers=(), **errors):
        def opener(metrics):
            stack = FakeStack(metrics, ready, leftovers, **errors)
            self.stacks.append(stack)
            return stack
        return opener


class RunTests(unittest.TestCase):
    """The order of the run, what is skipped, and that the stack is always removed."""

    def run_gate(self, manifest, recorder, stack_ready=True, leftovers=(), hold=None, **stack_errors):
        return gate.run_all(manifest, 'dozerdb:calendar-local', recorder.execute,
                            recorder.stack_opener(stack_ready, leftovers, **stack_errors), hold=hold)

    def statuses(self, rows):
        return [(row.name, row.outcome.status) for row in rows]

    def test_every_check_runs_in_order_with_the_stack_checks_last(self):
        recorder = Recorder()
        rows = self.run_gate(manifest(), recorder)
        self.assertEqual(self.statuses(rows), [(name, 'PASS') for name in (
            'jars', 'java-runtime', 'smoke-plugin', 'smoke-distribution', 'smoke-docker', 'metrics', 'query-log',
            'secure-connectors', 'recovery',
            'docker-plugins', 'plugin-authorization', 'sso-quickstart', 'outgoing-traffic',
            'stack', 'stack-metrics', 'oidc-fixture', 'oidc-java', 'oidc-browser', 'oidc-http', 'oidc-lifecycle',
            'cypher-flow', 'browser-flow')])
        self.assertTrue(recorder.stacks[0].metrics)
        self.assertTrue(recorder.stacks[0].closed)

    def test_the_help_lists_every_check_in_the_order_the_gate_runs_them(self):
        out = io.StringIO()
        with self.assertRaises(SystemExit), contextlib.redirect_stdout(out):
            gate.parse_arguments(['--help'])
        lines = out.getvalue().splitlines()
        found = [next(i for i, line in enumerate(lines) if line.split()[:1] == [check.name] and check.summary in line)
                 for check in release_checks.CHECKS]
        self.assertEqual(found, sorted(found))

    def test_checks_outside_the_stack_get_the_image_and_flows_get_the_stack(self):
        recorder = Recorder()
        self.run_gate(manifest(), recorder)
        self.assertEqual(recorder.contexts['smoke-docker'],
                         release_checks.Context(image='dozerdb:calendar-local', gds_version='2026.10.0'))
        self.assertEqual(recorder.contexts['cypher-flow'], recorder.stacks[0].context)

    def test_the_query_log_check_tests_the_image_on_every_form_and_prints_a_result_line(self):
        recorder = Recorder()
        self.run_gate(manifest(), recorder)
        check = release_checks.CHECKS[release_checks.NAMES.index('query-log')]
        self.assertEqual(check.command(recorder.contexts['query-log'])[1:],
                         ['scripts/query-log-check.py', '--image', 'dozerdb:calendar-local'])
        self.assertTrue(check.result_line)
        self.assertFalse(check.stack)

    def test_the_plugin_check_expects_the_open_gds_version_of_the_line(self):
        recorder = Recorder()
        self.run_gate(manifest(), recorder)
        command = release_checks.CHECKS[release_checks.NAMES.index('docker-plugins')].command
        arguments = command(recorder.contexts['docker-plugins'])
        self.assertEqual(arguments[arguments.index('--gds-version') + 1], '2026.10.0')
        self.assertEqual(arguments[arguments.index('--image') + 1], 'dozerdb:calendar-local')

    def test_the_cypher_flow_asks_the_stack_prometheus_when_the_stack_has_one(self):
        command = release_checks.CHECKS[release_checks.NAMES.index('cypher-flow')].command
        stack = release_checks.Context(image='dozerdb:calendar-local', origin='http://127.0.0.1:50101', password='pw',
                             prometheus_url='http://127.0.0.1:50103')
        self.assertEqual(command(stack)[1:], ['scripts/cypher-flow.py', 'http://127.0.0.1:50101', 'pw',
                                              '--prometheus', 'http://127.0.0.1:50103'])
        without_metrics = release_checks.Context(image='dozerdb:calendar-local', origin='http://127.0.0.1:50101', password='pw')
        self.assertEqual(command(without_metrics)[1:], ['scripts/cypher-flow.py', 'http://127.0.0.1:50101', 'pw'])

    def test_the_browser_flow_asks_the_stack_prometheus_when_the_stack_has_one(self):
        command = release_checks.CHECKS[release_checks.NAMES.index('browser-flow')].command
        stack = release_checks.Context(image='dozerdb:calendar-local', origin='http://127.0.0.1:50101', password='pw',
                             prometheus_url='http://127.0.0.1:50103')
        self.assertEqual(command(stack), ['node', 'scripts/browser-flow.mjs', 'http://127.0.0.1:50101', 'pw',
                                          '--prometheus', 'http://127.0.0.1:50103'])
        without_metrics = release_checks.Context(image='dozerdb:calendar-local', origin='http://127.0.0.1:50101', password='pw')
        self.assertEqual(command(without_metrics), ['node', 'scripts/browser-flow.mjs', 'http://127.0.0.1:50101', 'pw'])

    def test_the_browser_flow_keeps_its_screenshots_in_the_log_directory_of_the_run(self):
        command = release_checks.CHECKS[release_checks.NAMES.index('browser-flow')].command
        stack = release_checks.Context(image='dozerdb:calendar-local', origin='http://127.0.0.1:50101', password='pw',
                                       logs='/logs/release-gate/20260101-000000-abc123')
        self.assertEqual(command(stack), ['node', 'scripts/browser-flow.mjs', 'http://127.0.0.1:50101', 'pw',
                                          '--log-dir', '/logs/release-gate/20260101-000000-abc123/browser-flow'])

    def browser_flow(self, script):
        """Runs script, an ES module body, with parseArgs and freshLogDir imported from scripts/browser-flow.mjs."""
        node = shutil.which('node')
        if not node or not (SCRIPTS.parent / 'node_modules/playwright').exists():
            self.skipTest('Node or the installed Node modules are missing')
        prelude = f"import {{ parseArgs, freshLogDir }} from {json.dumps(str(SCRIPTS / 'browser-flow.mjs'))};\n"
        return subprocess.run([node, '--input-type=module', '-e', prelude + script], capture_output=True, text=True,
                              check=True).stdout

    def test_the_browser_flow_writes_to_the_directory_it_is_given_or_its_default(self):
        given = json.loads(self.browser_flow(
            "console.log(JSON.stringify(parseArgs(['http://x', 'pw', '--log-dir', 'relative/flow']).logDir))"))
        self.assertEqual(given, str(pathlib.Path.cwd() / 'relative/flow'))
        default = json.loads(self.browser_flow("console.log(JSON.stringify(parseArgs(['http://x', 'pw']).logDir))"))
        self.assertEqual(default, str(SCRIPTS.parent / '.build/logs/browser-flow'))

    def test_the_browser_flow_empties_its_directory_and_no_other(self):
        with tempfile.TemporaryDirectory() as directory:
            run = pathlib.Path(directory) / 'run-a' / 'browser-flow'
            other = pathlib.Path(directory) / 'run-b' / 'browser-flow'
            for path in (run, other):
                path.mkdir(parents=True)
                (path / '01-old.png').write_bytes(b'png')
            self.browser_flow(f"freshLogDir({json.dumps(str(run))});")
            self.assertTrue(run.is_dir())
            self.assertEqual(list(run.iterdir()), [])
            self.assertEqual([path.name for path in other.iterdir()], ['01-old.png'])

    def test_the_browser_flow_still_runs_as_a_script(self):
        self.browser_flow('')  # skips without Node
        result = subprocess.run(['node', str(SCRIPTS / 'browser-flow.mjs')], capture_output=True, text=True)
        self.assertEqual(result.returncode, 2)
        self.assertIn('Usage: node scripts/browser-flow.mjs', result.stderr)

    def test_both_flows_say_what_they_leave_unchecked_without_the_stack_prometheus(self):
        flows = {check.name: check for check in release_checks.CHECKS if getattr(check, 'without_prometheus', None)}
        self.assertEqual(sorted(flows), ['browser-flow', 'cypher-flow'])
        self.assertIn('metrics', flows['cypher-flow'].without_prometheus)
        self.assertIn(':sysinfo', flows['browser-flow'].without_prometheus)

    def test_the_oidc_lanes_run_against_the_stack_fixture_after_its_own_check(self):
        recorder = Recorder()
        self.run_gate(manifest(), recorder)
        lanes = ['oidc-fixture', 'oidc-java', 'oidc-browser', 'oidc-http', 'oidc-lifecycle']
        self.assertEqual([name for name in recorder.ran if name.startswith('oidc-')], lanes)
        stack = recorder.stacks[0].context
        scripts = {'oidc-fixture': ['scripts/oidc-fixture.py', 'check'], 'oidc-java': ['scripts/oidc-java-check.py'],
                   'oidc-browser': ['scripts/oidc-browser-check.py'], 'oidc-http': ['scripts/oidc-http-check.py'],
                   'oidc-lifecycle': ['scripts/oidc-lifecycle-check.py']}
        for name in lanes:
            check = release_checks.CHECKS[release_checks.NAMES.index(name)]
            with self.subTest(lane=name):
                self.assertEqual(recorder.contexts[name], stack)
                self.assertEqual(check.command(stack)[1:], [*scripts[name], '--state', stack.fixture_state])
                self.assertTrue(check.stack and check.fixture and check.security and check.result_line)

    def test_the_plugin_authorization_check_tests_the_image_outside_the_stack(self):
        recorder = Recorder()
        self.run_gate(manifest(), recorder)
        check = release_checks.CHECKS[release_checks.NAMES.index('plugin-authorization')]
        self.assertEqual(check.command(recorder.contexts['plugin-authorization'])[1:],
                         ['scripts/plugin-authorization-check.py', '--image', 'dozerdb:calendar-local'])
        self.assertTrue(check.security and check.result_line)
        self.assertFalse(check.stack)

    def test_the_security_rows_are_the_enterprise_security_acceptance_checks(self):
        self.assertEqual([check.name for check in release_checks.CHECKS if check.security], [
            'java-runtime', 'secure-connectors', 'recovery', 'plugin-authorization', 'oidc-fixture', 'oidc-java',
            'oidc-browser', 'oidc-http', 'oidc-lifecycle'])

    def test_the_stack_starts_the_oidc_fixture_when_any_fixture_lane_is_on(self):
        off = {name: False for name in ('oidc-fixture', 'oidc-java', 'oidc-browser', 'oidc-http', 'oidc-lifecycle')}
        self.assertFalse(release_checks.needs_fixture(manifest(security_acceptance=False, **{
            name.replace('-', '_'): value for name, value in off.items()}).checks))
        for name in off:
            with self.subTest(lane=name):
                self.assertTrue(release_checks.needs_fixture(manifest(**{
                    other.replace('-', '_'): other == name for other in off}).checks))

    def test_a_security_row_switched_off_fails_on_a_line_that_requires_security_acceptance(self):
        recorder = Recorder()
        rows = self.run_gate(manifest(java_runtime=False, recovery=False, oidc_java=False), recorder)
        self.assertNotIn('java-runtime', recorder.ran)
        self.assertNotIn('recovery', recorder.ran)
        self.assertNotIn('oidc-java', recorder.ran)
        detail = 'switched off in release-line.toml, but the line requires security acceptance'
        self.assertIn(gate.Row('java-runtime', gate.Outcome('FAIL', detail)), rows)
        self.assertIn(gate.Row('recovery', gate.Outcome('FAIL', detail)), rows)
        self.assertIn(gate.Row('oidc-java', gate.Outcome('FAIL', detail)), rows)
        self.assertEqual(gate.failed(rows), ['java-runtime', 'recovery', 'oidc-java'])
        self.assertEqual(gate.report(rows).splitlines()[-1], 'RESULT FAIL (java-runtime, recovery, oidc-java)')

    def test_every_security_row_switched_off_still_fails_when_no_stack_check_runs(self):
        recorder = Recorder()
        stack_off = {name.replace('-', '_'): False for name in release_checks.NAMES
                     if release_checks.CHECKS[release_checks.NAMES.index(name)].stack}
        rows = self.run_gate(manifest(**stack_off), recorder)
        self.assertEqual(recorder.stacks, [])
        self.assertEqual(gate.failed(rows), ['oidc-fixture', 'oidc-java', 'oidc-browser', 'oidc-http',
                                             'oidc-lifecycle'])
        self.assertIn(('cypher-flow', 'SKIP'), self.statuses(rows))

    def test_a_security_row_switched_off_is_a_skip_on_a_line_without_security_acceptance(self):
        recorder = Recorder()
        rows = self.run_gate(manifest(security_acceptance=False, recovery=False), recorder)
        self.assertIn(gate.Row('recovery', gate.Outcome('SKIP', 'disabled in release-line.toml')), rows)
        self.assertEqual(gate.failed(rows), [])

    def test_a_disabled_check_is_skipped_without_running_and_does_not_fail_the_run(self):
        recorder = Recorder()
        rows = self.run_gate(manifest(metrics=False, docker_plugins=False), recorder)
        self.assertNotIn('metrics', recorder.ran)
        self.assertIn(('metrics', 'SKIP'), self.statuses(rows))
        self.assertIn(('docker-plugins', 'SKIP'), self.statuses(rows))
        self.assertEqual(rows[5].outcome.detail, 'disabled in release-line.toml')
        self.assertEqual(gate.failed(rows), [])

    def test_a_skip_names_the_manifest_that_disabled_the_check(self):
        recorder = Recorder()
        variant = release_line.Manifest('lts', '5.26.32', '1.0.0', 'graphstack/dozerdb:5.26.32-1.0.0', '5.26',
                                        'dozerdb:lts-local', '2.13.14', manifest(metrics=False).checks,
                                        source='lts-dry-run.toml')
        rows = self.run_gate(variant, recorder)
        self.assertEqual(rows[5], gate.Row('metrics', gate.Outcome('SKIP', 'disabled in lts-dry-run.toml')))

    def test_with_the_stack_metrics_off_the_stack_starts_without_them(self):
        recorder = Recorder()
        rows = self.run_gate(manifest(metrics=False, stack_metrics=False), recorder)
        self.assertFalse(recorder.stacks[0].metrics)
        self.assertIn(('stack-metrics', 'SKIP'), self.statuses(rows))
        self.assertIsNone(recorder.contexts['browser-flow'].prometheus_url)

    def test_no_stack_starts_when_no_check_needs_it(self):
        recorder = Recorder()
        rows = self.run_gate(manifest(stack_metrics=False, oidc_fixture=False, oidc_java=False, oidc_browser=False,
                                      oidc_http=False, oidc_lifecycle=False, cypher_flow=False, browser_flow=False),
                             recorder)
        self.assertEqual(recorder.stacks, [])
        self.assertNotIn('stack', [row.name for row in rows])

    def test_a_stack_that_is_not_ready_fails_its_checks_without_running_them_and_is_removed(self):
        recorder = Recorder()
        rows = self.run_gate(manifest(), recorder, stack_ready=False)
        self.assertNotIn('cypher-flow', recorder.ran)
        self.assertIn(gate.Row('cypher-flow', gate.Outcome('FAIL', 'not run: the stack is not ready')), rows)
        self.assertTrue(recorder.stacks[0].closed)

    def test_a_failed_check_does_not_stop_the_others(self):
        recorder = Recorder(fail=('smoke-plugin',))
        rows = self.run_gate(manifest(), recorder)
        self.assertEqual(gate.failed(rows), ['smoke-plugin'])
        self.assertIn('browser-flow', recorder.ran)

    def test_ctrl_c_stops_the_run_removes_the_stack_and_fails(self):
        recorder = Recorder(interrupt=('cypher-flow',))
        rows = self.run_gate(manifest(), recorder)
        self.assertNotIn('browser-flow', recorder.ran)
        self.assertTrue(recorder.stacks[0].closed)
        self.assertEqual(rows[-1], gate.Row('interrupted', gate.Outcome('FAIL', 'stopped by Ctrl-C or SIGTERM')))

    def test_a_check_that_crashes_fails_alone_and_the_run_goes_on(self):
        recorder = Recorder(crash=('browser-flow', 'jars'))
        rows = self.run_gate(manifest(), recorder)
        self.assertEqual(gate.failed(rows), ['jars', 'browser-flow'])
        self.assertIn(gate.Row('browser-flow', gate.Outcome(
            'FAIL', "crashed: FileNotFoundError: [Errno 2] No such file or directory: 'node'")), rows)
        self.assertIn('cypher-flow', recorder.ran)
        self.assertTrue(recorder.stacks[0].closed)

    def test_a_stack_that_crashes_while_starting_fails_its_checks_and_is_removed(self):
        recorder = Recorder()
        rows = self.run_gate(manifest(), recorder, start_error=FileNotFoundError(2, 'No such file', 'docker'))
        self.assertEqual(gate.failed(rows), ['stack', 'stack-metrics', 'oidc-fixture', 'oidc-java', 'oidc-browser', 'oidc-http', 'oidc-lifecycle',
                                          'cypher-flow', 'browser-flow'])
        self.assertEqual(next(row for row in rows if row.name == 'stack').outcome.detail, "crashed: FileNotFoundError: [Errno 2] No such file: 'docker'")
        self.assertTrue(recorder.stacks[0].closed)

    def test_a_stack_that_cannot_even_be_set_up_fails_its_checks(self):
        def opener(metrics):
            raise OSError('no free port')
        rows = gate.run_all(manifest(), 'dozerdb:calendar-local', Recorder().execute, opener)
        self.assertEqual(gate.failed(rows), ['stack', 'stack-metrics', 'oidc-fixture', 'oidc-java', 'oidc-browser', 'oidc-http', 'oidc-lifecycle',
                                          'cypher-flow', 'browser-flow'])
        self.assertEqual(next(row for row in rows if row.name == 'stack').outcome.detail, 'crashed: OSError: no free port')

    def test_a_teardown_that_crashes_is_a_failed_row(self):
        recorder = Recorder()
        rows = self.run_gate(manifest(), recorder, close_error=OSError('docker daemon gone'))
        self.assertEqual(rows[-1], gate.Row('teardown', gate.Outcome('FAIL', 'crashed: OSError: docker daemon gone')))

    def test_what_the_teardown_left_behind_fails_the_run(self):
        recorder = Recorder()
        rows = self.run_gate(manifest(), recorder, leftovers=['volumes: 3f2a'])
        self.assertEqual(rows[-1], gate.Row('teardown', gate.Outcome('FAIL', 'left volumes: 3f2a')))

    def test_hold_sees_the_results_while_the_stack_still_runs(self):
        recorder = Recorder()
        seen = []
        self.run_gate(manifest(), recorder, hold=lambda rows, stack: seen.append((len(rows), stack.closed)))
        self.assertEqual(seen, [(22, False)])
        self.assertTrue(recorder.stacks[0].closed)


class ExecuteTests(unittest.TestCase):
    """A check whose process cannot even start is a failed row with the error in its log, never a crashed gate."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.logs = pathlib.Path(directory.name)

    def execute(self, command):
        check = release_checks.Check('lost', 'a check whose program is missing', command, True, 10)
        with contextlib.redirect_stdout(io.StringIO()):
            return gate.execute(check, release_checks.Context(), self.logs)

    def test_a_missing_program_fails_the_check_with_the_error_in_its_log(self):
        row = self.execute(lambda context: [str(self.logs / 'no-such-program')])
        self.assertEqual((row.name, row.outcome.status), ('lost', 'FAIL'))
        self.assertIn('FileNotFoundError', row.outcome.detail)
        self.assertIn('FileNotFoundError', (self.logs / 'lost.log').read_text())

    def flow(self, context):
        check = release_checks.Check('flow', 'a flow that passes', lambda c: [sys.executable, '-c',
                                     'print("SKIP     metrics lifecycle: no --prometheus"); print("RESULT PASS")'],
                                     True, 30, stack=True, without_prometheus='metrics assertions skipped')
        with contextlib.redirect_stdout(io.StringIO()):
            return gate.execute(check, context, self.logs)

    def test_a_flow_run_without_the_stack_prometheus_passes_saying_what_it_skipped(self):
        row = self.flow(release_checks.Context(origin='http://127.0.0.1:1', password='pw'))
        self.assertEqual(row.outcome, gate.Outcome('PASS', 'metrics assertions skipped: stack-metrics off'))

    def test_a_flow_run_with_the_stack_prometheus_passes_plainly(self):
        row = self.flow(release_checks.Context(origin='http://127.0.0.1:1', password='pw',
                                               prometheus_url='http://127.0.0.1:2'))
        self.assertEqual(row.outcome, gate.Outcome('PASS'))

    def test_a_check_is_told_the_log_directory_of_the_run(self):
        seen = []

        def command(context):
            seen.append(context)
            return [sys.executable, '-c', 'print("RESULT PASS")']

        row = self.execute(command)
        self.assertEqual(row.outcome, gate.Outcome('PASS'))
        self.assertEqual([context.logs for context in seen], [str(self.logs)])

    def test_a_command_that_cannot_be_built_fails_the_check(self):
        row = self.execute(lambda context: [context.origin + '/x'])
        self.assertEqual(row.outcome.status, 'FAIL')
        self.assertIn('TypeError', (self.logs / 'lost.log').read_text())


def targets(*active):
    return {'status': 'success', 'data': {'activeTargets': list(active), 'droppedTargets': []}}


def target(health, job='neo4j', error=''):
    return {'labels': {'instance': 'dozerdb:2004', 'job': job}, 'health': health, 'lastError': error}


def vector(*series):
    return {'status': 'success', 'data': {'resultType': 'vector', 'result': list(series)}}


HEAP_SERIES = {'metric': {'__name__': 'neo4j_dbms_vm_heap_used', 'instance': 'dozerdb:2004', 'job': 'neo4j'},
               'value': [1793368800.0, '123456789']}


class StackMetricsReadinessTests(unittest.TestCase):
    """The stack's monitoring is ready when Prometheus scrapes DozerDB and Graphite holds a value from it."""

    def test_an_up_target_with_the_heap_gauge_scraped_is_ready(self):
        self.assertIsNone(gate.prometheus_problem(targets(target('up')), vector(HEAP_SERIES)))

    def test_no_target_of_the_neo4j_job_yet(self):
        self.assertEqual(gate.prometheus_problem(targets(), vector()), 'no target of job neo4j yet')
        self.assertEqual(gate.prometheus_problem(targets(target('up', job='other')), vector(HEAP_SERIES)),
                         'no target of job neo4j yet')

    def test_a_target_that_is_not_up_is_named_with_its_error(self):
        self.assertEqual(gate.prometheus_problem(targets(target('down', error='connection refused')), vector()),
                         'target dozerdb:2004 down: connection refused')

    def test_an_up_target_without_the_heap_gauge(self):
        self.assertEqual(gate.prometheus_problem(targets(target('up')), vector()),
                         'no neo4j_dbms_vm_heap_used series yet')

    def test_graphite_storing_series_under_the_prefix_is_ready(self):
        # The find API's answer for neo4j.*; carbon creates a series only when a value for it arrives.
        found = [{'text': 'dbms', 'id': 'neo4j.dbms', 'allowChildren': 1, 'expandable': 1, 'leaf': 0}]
        self.assertIsNone(gate.graphite_problem(found))

    def test_graphite_without_series_under_the_prefix(self):
        self.assertEqual(gate.graphite_problem([]), 'no series under neo4j. stored yet')


class EvidenceTests(unittest.TestCase):
    """The run's evidence: expected and actual outcome per row, scenario names without probe details, and no secret."""

    LOG = '\n'.join([
        'PASS docker-packaging image-filesystem: no world-writable path under /var/lib/neo4j (canary-detail)',
        'FAIL docker-packaging user-neo4j: mode 777 /data',
        'SKIP docker-packaging root-mode: not selected with --probe',
        'MEASURE revocation-to-expiry 118.7',
        'EVIDENCE /tmp/recovery-1/evidence.json',
        'RESULT FAIL (1 failed)'])

    def test_a_log_gives_scenario_names_and_counts_but_never_a_probe_detail(self):
        found = gate.scenarios(self.LOG)
        self.assertEqual(found['counts'], {'PASS': 1, 'FAIL': 1, 'SKIP': 1})
        self.assertEqual(found['scenarios'], ['PASS docker-packaging image-filesystem',
                                              'FAIL docker-packaging user-neo4j', 'SKIP docker-packaging root-mode'])
        self.assertEqual(found['measurements'], {'revocation-to-expiry': 118.7})
        self.assertEqual(found['files'], ['/tmp/recovery-1/evidence.json'])
        self.assertNotIn('canary-detail', repr(found))

    def document(self, checks=None, rows=None, secrets=()):
        variant = manifest(**(checks or {}))
        rows = rows or [gate.Row('recovery', gate.Outcome('PASS'), 12.34, gate.ROOT / '.build/r/recovery.log',
                                 '2026-11-15T10:00:00+00:00')]
        return gate.evidence_document('r1', variant, 'dozerdb:calendar-local', rows,
                                      {'recovery': gate.scenarios(self.LOG)},
                                      {'private': {'commit': 'abc'}, 'upstream': {'commit': 'def'}}, secrets)

    def test_each_row_has_its_expected_and_actual_outcome_timing_and_proof(self):
        document = self.document()
        row = document['rows'][0]
        self.assertEqual({key: row[key] for key in ('name', 'security', 'expected', 'actual', 'seconds', 'started')},
                         {'name': 'recovery', 'security': True, 'expected': 'PASS', 'actual': 'PASS', 'seconds': 12.3,
                          'started': '2026-11-15T10:00:00+00:00'})
        self.assertEqual(row['counts'], {'PASS': 1, 'FAIL': 1, 'SKIP': 1})
        self.assertEqual((document['private'], document['upstream']), ({'commit': 'abc'}, {'commit': 'def'}))
        self.assertEqual((document['result'], document['unexpected'], document['securityAcceptance']),
                         ('PASS', [], True))

    def test_a_security_row_switched_off_is_expected_to_pass_and_listed_as_unexpected(self):
        rows = [gate.Row('oidc-java', gate.Outcome('FAIL', 'switched off in release-line.toml, but the line requires '
                                                           'security acceptance')),
                gate.Row('metrics', gate.Outcome('SKIP', 'disabled in release-line.toml'))]
        document = self.document({'oidc_java': False, 'metrics': False}, rows)
        self.assertEqual([(row['name'], row['expected'], row['actual']) for row in document['rows']],
                         [('oidc-java', 'PASS', 'FAIL'), ('metrics', 'SKIP', 'SKIP')])
        self.assertEqual(document['unexpected'], ['oidc-java'])
        self.assertEqual(document['result'], 'FAIL (oidc-java)')

    def test_every_secret_given_is_redacted(self):
        rows = [gate.Row('stack', gate.Outcome('FAIL', 'login as neo4j with s3cret-password refused'))]
        text = json.dumps(self.document(rows=rows, secrets=('s3cret-password',)))
        self.assertNotIn('s3cret-password', text)
        self.assertIn('[redacted]', text)

    def test_the_security_database_profile_is_read_from_the_stack_without_the_password(self):
        profile = gate.security_database_profile(gate.STACK.read_text())
        self.assertEqual(profile['NEO4J_server_bolt_tls__level'], 'REQUIRED')
        self.assertEqual(profile['NEO4J_dbms_security_oidc_fixture_auth__flow'], 'pkce')
        self.assertNotIn('NEO4J_AUTH', profile)
        self.assertNotIn('NEO4J_server_metrics_filter', profile)  # the gate's own DozerDB service, not the fixture's

    def test_a_password_in_a_profile_value_is_masked(self):
        profile = gate.security_database_profile(gate.STACK.read_text())
        options = profile['NEO4J_server_jvm_additional']
        self.assertIn('-Djavax.net.ssl.trustStorePassword=[masked]', options)
        self.assertNotIn('Password=fixture-trust', options)
        self.assertIn('-Djavax.net.ssl.trustStore=/tmp/fixture-trust.p12', options)
        masked = gate.security_database_profile('services:\n  security-db:\n    environment:\n'
                                                '      NEO4J_dbms_ssl_policy_bolt_private__key__password: s3cret\n'
                                                '      NEO4J_x: -Dclient.secret=abc -Dkey.password=def other\n')
        self.assertEqual(masked, {'NEO4J_dbms_ssl_policy_bolt_private__key__password': '[masked]',
                                  'NEO4J_x': '-Dclient.secret=[masked] -Dkey.password=[masked] other'})

    def test_the_fixture_secrets_are_every_password_and_client_secret_of_its_state(self):
        config = {'userPasswords': {'external_reader': 'reader-pw'}, 'secrets': {'service': 'svc-secret'},
                  'native': {'admin': 'native-pw'}, 'owner': 'not-a-credential'}
        self.assertEqual(sorted(gate.fixture_secrets(config)), ['native-pw', 'reader-pw', 'svc-secret'])

    def test_a_fixture_secret_in_a_lane_failure_is_redacted(self):
        secrets = gate.fixture_secrets({'userPasswords': {'external_reader': 'reader-pw-canary'},
                                        'secrets': {'service': 'svc-secret-canary'}, 'native': {}})
        rows = [gate.Row('oidc-http', gate.Outcome('FAIL', 'exit status 1: HTTPError: client_secret=svc-secret-canary '
                                                           'password=reader-pw-canary'))]
        text = json.dumps(self.document(rows=rows, secrets=(gate.smoke.PASSWORD, *secrets)))
        self.assertNotIn('svc-secret-canary', text)
        self.assertNotIn('reader-pw-canary', text)
        self.assertEqual(text.count('[redacted]'), 2)


class ExportRedactionTests(unittest.TestCase):
    """Every exported file of a run is redacted, not only evidence.json: the copied evidence files and the fixture's."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.logs = pathlib.Path(directory.name)
        self.source = self.logs / 'work' / 'evidence.json'
        self.source.parent.mkdir()
        self.source.write_text(json.dumps({'detail': 'login with svc-secret-canary refused'}))
        (self.logs / 'recovery.log').write_text(f'PASS docker probe: ok\nEVIDENCE {self.source}\nRESULT PASS\n')

    def test_a_copied_evidence_file_is_redacted(self):
        rows = [gate.Row('recovery', gate.Outcome('PASS'), 1.0, self.logs / 'recovery.log')]
        found = gate.collect(rows, self.logs, secrets=('svc-secret-canary',))
        self.assertEqual(len(found['recovery']['files']), 1)
        text = (self.logs / 'evidence' / 'recovery.json').read_text()
        self.assertNotIn('svc-secret-canary', text)
        self.assertEqual(json.loads(text), {'detail': 'login with [redacted] refused'})

    def test_the_export_redacts_every_file_it_writes_or_keeps(self):
        fixture = self.logs / 'oidc-private-evidence.json'
        fixture.write_text(json.dumps({'results': ['token reader-pw-canary refused']}))
        rows = [gate.Row('recovery', gate.Outcome('FAIL', 'exit status 1: svc-secret-canary'), 1.0,
                         self.logs / 'recovery.log')]
        with mock.patch.object(gate, 'identities', return_value={}):
            path = gate.write_evidence('r1', manifest(), 'dozerdb:calendar-local', rows, self.logs,
                                       secrets=('svc-secret-canary', 'reader-pw-canary'))
        exported = [path, self.logs / 'evidence' / 'recovery.json', fixture]
        for exported_file in exported:
            with self.subTest(file=exported_file.name):
                text = exported_file.read_text()
                self.assertNotIn('svc-secret-canary', text)
                self.assertNotIn('reader-pw-canary', text)
        self.assertIn('[redacted]', fixture.read_text())
        self.assertIn('[redacted]', (self.logs / 'evidence' / 'recovery.json').read_text())

    def test_the_fixture_evidence_is_redacted_in_place(self):
        fixture = self.logs / 'oidc-private-evidence.json'
        fixture.write_text(json.dumps({'results': ['token reader-pw-canary refused']}))
        gate.redact_file(fixture, ('reader-pw-canary',))
        self.assertNotIn('reader-pw-canary', fixture.read_text())
        self.assertEqual(json.loads(fixture.read_text()), {'results': ['token [redacted] refused']})


if __name__ == '__main__':
    unittest.main()
