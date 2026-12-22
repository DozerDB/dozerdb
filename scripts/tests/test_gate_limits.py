# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The release gate's row time limits: one factor scales them all, the defaults hold the measured durations, and a
row that reaches its limit says how far it got and what its processes and containers were doing."""
import contextlib
import importlib.util
import io
import json
import pathlib
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

SCRIPTS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
spec = importlib.util.spec_from_file_location('release_gate', SCRIPTS / 'release-gate.py')
gate = importlib.util.module_from_spec(spec)
spec.loader.exec_module(gate)
import release_checks  # noqa: E402
import wait_limit  # noqa: E402


# The rows that run a process with a time limit (a Readiness row is judged while the stack starts).
TIMED = [check for check in release_checks.CHECKS if isinstance(check, release_checks.Check)]


def check_named(name):
    return next(check for check in release_checks.CHECKS if check.name == name)


class FactorTests(unittest.TestCase):
    def test_one_factor_scales_every_row_limit(self):
        for check in TIMED:
            with self.subTest(check=check.name):
                self.assertEqual(release_checks.limit(check, 1), check.timeout)
                self.assertEqual(release_checks.limit(check, 2), 2 * check.timeout)

    def test_a_scaled_limit_is_rounded_up_to_whole_seconds(self):
        check = release_checks.Check('x', 'x', lambda c: [], True, 300)
        self.assertEqual(release_checks.limit(check, 1.25), 375)
        self.assertEqual(release_checks.limit(check, 1.001), 301)

    def test_the_factor_comes_from_the_environment_and_defaults_to_one(self):
        self.assertEqual(release_checks.time_factor({}), 1)
        self.assertEqual(release_checks.time_factor({release_checks.TIME_FACTOR_VARIABLE: '2.5'}), 2.5)

    def test_a_factor_that_is_not_a_positive_number_stops_with_a_message(self):
        for value in ('', 'twice', '0', '-1', 'inf', 'nan'):
            with self.subTest(value=value), self.assertRaises(ValueError) as raised:
                release_checks.time_factor({release_checks.TIME_FACTOR_VARIABLE: value})
            self.assertIn(release_checks.TIME_FACTOR_VARIABLE, str(raised.exception))

    def test_a_factor_below_one_is_refused(self):
        # A factor only raises the limits: below 1 it would cut a row below the limit its measurements set.
        for value in ('0.5', '0.999'):
            with self.subTest(value=value), self.assertRaises(ValueError) as raised:
                release_checks.time_factor({release_checks.TIME_FACTOR_VARIABLE: value})
            self.assertIn('at least 1', str(raised.exception))
        self.assertEqual(release_checks.time_factor({release_checks.TIME_FACTOR_VARIABLE: '1'}), 1)

    def test_a_factor_is_a_plain_decimal_number(self):
        for value in ('1_5', '2e0', '+2', '0x2'):
            with self.subTest(value=value), self.assertRaises(ValueError):
                release_checks.time_factor({release_checks.TIME_FACTOR_VARIABLE: value})
        self.assertEqual(release_checks.time_factor({release_checks.TIME_FACTOR_VARIABLE: ' 1.5 '}), 1.5)

    def test_the_flag_wins_over_the_environment(self):
        environ = {release_checks.TIME_FACTOR_VARIABLE: '3'}
        self.assertEqual(gate.chosen_factor(gate.parse_arguments([]), environ), 3)
        self.assertEqual(gate.chosen_factor(gate.parse_arguments(['--time-factor', '1.5']), environ), 1.5)
        self.assertEqual(gate.chosen_factor(gate.parse_arguments([]), {}), 1)

    def test_a_flag_that_is_not_a_positive_number_is_refused(self):
        for value in ('0', '0.5'):
            with self.subTest(value=value), contextlib.redirect_stderr(io.StringIO()), \
                    self.assertRaises(SystemExit):
                gate.parse_arguments(['--time-factor', value])

    def test_the_checks_inherit_the_factor_and_a_wait_limit_scaled_by_it(self):
        self.assertEqual(gate.scaled_environment({}, 2),
                         {release_checks.TIME_FACTOR_VARIABLE: '2', wait_limit.VARIABLE: '240'})
        self.assertEqual(gate.scaled_environment({}, 1.25),
                         {release_checks.TIME_FACTOR_VARIABLE: '1.25', wait_limit.VARIABLE: '150'})

    def test_a_wait_limit_set_by_hand_is_kept(self):
        self.assertEqual(gate.scaled_environment({wait_limit.VARIABLE: '200'}, 2),
                         {release_checks.TIME_FACTOR_VARIABLE: '2'})

    def test_factor_one_changes_no_wait_limit(self):
        self.assertEqual(gate.scaled_environment({}, 1), {release_checks.TIME_FACTOR_VARIABLE: '1'})


class DefaultLimitTests(unittest.TestCase):
    """Each base limit holds the row's measured durations with a clear margin: at least six times its median and
    twice the longest passing run that was measured, and never below the limit the row had before."""

    def test_every_check_has_a_measurement(self):
        self.assertEqual(set(release_checks.MEASURED), {check.name for check in TIMED})

    def test_every_base_limit_has_the_margin_over_its_measurements(self):
        for check in TIMED:
            median, longest = release_checks.MEASURED[check.name]
            with self.subTest(check=check.name):
                self.assertGreaterEqual(check.timeout, 6 * median)
                self.assertGreaterEqual(check.timeout, 2 * longest)

    def test_the_rows_that_reached_their_limit_under_load_were_raised(self):
        # secure-connectors stopped at 1200 s with 94 of 147 checks done; recovery passed in 1205 s of 1800 s.
        self.assertGreaterEqual(check_named('secure-connectors').timeout, 2400)
        self.assertGreaterEqual(check_named('recovery').timeout, 3600)

    def test_the_fixture_row_outlasts_the_fixture_scripts_own_probe_limit(self):
        self.assertGreater(check_named('oidc-fixture').timeout, 900)


SECURE_LOG = '''$ python3 scripts/secure-connectors-check.py --image dozerdb:lts-local
PASS docker https-queries: authenticated transactional and Query API requests
Changed password for user 'neo4j'.
FAIL docker bolt-plaintext: AssertionError
SKIP docker provider-trust: no JAVA_HOME
PASS distribution file-import-certificates-refused: startup refused: hardened requires server.directories.import
Changed password for user 'neo4j'. IMPORTANT: this change will only take effect if performed before the database is started.
'''


class ProgressTests(unittest.TestCase):
    def test_the_check_lines_are_counted_and_the_last_one_is_named(self):
        self.assertEqual(gate.progress(SECURE_LOG),
                         ({'PASS': 2, 'FAIL': 1, 'SKIP': 1},
                          'PASS distribution file-import-certificates-refused: startup refused: hardened requires '
                          'server.directories.import'))

    def test_a_log_without_check_lines_names_its_last_line(self):
        self.assertEqual(gate.progress('$ python3 x.py\nstarting\n\n'), ({'PASS': 0, 'FAIL': 0, 'SKIP': 0}, None))

    def test_the_detail_says_how_far_the_row_got(self):
        detail = gate.limit_detail(2400, 1200, 2, gate.progress(SECURE_LOG), quiet=3.4)
        self.assertEqual(detail, 'stopped after its time limit of 2400 s (1200 s x 2); 2 PASS, 1 FAIL, 1 SKIP so far, '
                                 'last: PASS distribution file-import-certificates-refused; output quiet for 3 s '
                                 'before the stop; process and container state in its log')

    def test_without_a_factor_and_without_check_lines_the_detail_is_short(self):
        detail = gate.limit_detail(900, 900, 1, gate.progress('$ x\n'), quiet=640)
        self.assertEqual(detail, 'stopped after its time limit of 900 s; no check line yet; output quiet for 640 s '
                                 'before the stop; process and container state in its log')


PS = '''  100     1 01:02:03 /bin/zsh
  200   100    20:00 python3 scripts/release-gate.py
  300   200    19:59 python3 scripts/secure-connectors-check.py --image dozerdb:lts-local
  310   300    05:00 /opt/java/bin/java TrustedHttpsProbe.java https://localhost:1
  320   300    04:59 docker exec dozer-smoke-docker-1 bash -c exec 3<>/dev/tcp/127.0.0.1/7687
  321   320    04:59 docker-helper
  400   200    00:01 docker ps
'''


class Docker:
    """Answers the commands the state capture runs, as a canned shell; records them."""

    def __init__(self, ps=PS, listing='', inspected=(), logs=None):
        self.answers = {'ps': ps, 'list': listing, 'inspect': json.dumps(list(inspected))}
        self.logs = logs or {}
        self.commands = []

    def __call__(self, command, **kwargs):
        self.commands.append(command)
        if command[0] == 'ps':
            out = self.answers['ps']
        elif command[:3] == ['docker', 'ps', '--all']:
            out = self.answers['list']
        elif command[:2] == ['docker', 'inspect']:
            out = self.answers['inspect']
        elif command[:2] == ['docker', 'logs']:
            out = self.logs.get(command[-1], '')
        else:
            raise AssertionError(command)
        return subprocess.CompletedProcess(command, 0, out, '')


def container(name, created, status='running', exit_code=0, health=None, image='dozerdb:lts-local', service=None):
    state = {'Status': status, 'Running': status == 'running', 'ExitCode': exit_code,
             'StartedAt': created, 'FinishedAt': '0001-01-01T00:00:00Z'}
    if health:
        state['Health'] = {'Status': health}
    labels = {'com.docker.compose.service': service} if service else {}
    return {'Id': name + '0' * 8, 'Name': '/' + name, 'Created': created, 'State': state,
            'Config': {'Image': image, 'Labels': labels}}


class StateTests(unittest.TestCase):
    def test_the_processes_shown_are_the_checks_own_tree(self):
        self.assertEqual(gate.descendants(PS, 300), [
            '300 19:59 python3 scripts/secure-connectors-check.py --image dozerdb:lts-local',
            '310 05:00 /opt/java/bin/java TrustedHttpsProbe.java https://localhost:1',
            '320 04:59 docker exec dozer-smoke-docker-1 bash -c exec 3<>/dev/tcp/127.0.0.1/7687',
            '321 04:59 docker-helper'])

    def test_a_containers_created_before_the_row_started_are_not_its_own(self):
        inspected = [container('earlier', '2026-11-19T14:59:59.999999999Z'),
                     container('own', '2026-11-19T15:00:00.123456789Z')]
        own = gate.created_since(inspected, '2026-11-19T15:00:00+00:00')
        self.assertEqual([entry['Name'] for entry in own], ['/own'])

    def test_a_row_without_the_stack_shows_the_containers_of_the_image_it_started(self):
        docker = Docker(listing='aaa\nbbb\n',
                        inspected=[container('dozer-smoke-docker-1', '2026-11-19T15:01:00Z', health='starting'),
                                   container('someone-elses', '2026-11-19T14:00:00Z')],
                        logs={'dozer-smoke-docker-1': 'line 1\nINFO  Started.\n'})
        context = release_checks.Context(image='dozerdb:lts-local')
        text = gate.limit_state(300, context, '2026-11-19T15:00:00+00:00', run=docker)
        self.assertIn(['docker', 'ps', '--all', '--quiet', '--no-trunc', '--filter', 'ancestor=dozerdb:lts-local'],
                      docker.commands)
        self.assertIn('310 05:00 /opt/java/bin/java TrustedHttpsProbe.java https://localhost:1', text)
        self.assertIn('dozer-smoke-docker-1: running, health starting, exit code 0, started 2026-11-19T15:01:00Z, '
                      'image dozerdb:lts-local', text)
        self.assertIn('INFO  Started.', text)
        self.assertNotIn('someone-elses', text)
        self.assertNotIn(['docker', 'logs', '--tail', str(gate.LOG_TAIL), 'someone-elses'], docker.commands)

    def test_a_stack_row_shows_the_containers_of_the_stack_project(self):
        docker = Docker(listing='ccc\n', inspected=[container('dozerdb-gate-r1-dozerdb-1', '2026-11-19T14:00:00Z',
                                                              status='exited', exit_code=137)])
        context = release_checks.Context(image='dozerdb:lts-local', project='dozerdb-gate-r1')
        text = gate.limit_state(300, context, '2026-11-19T15:00:00+00:00', run=docker)
        self.assertIn(['docker', 'ps', '--all', '--quiet', '--no-trunc', '--filter',
                       'label=com.docker.compose.project=dozerdb-gate-r1'], docker.commands)
        self.assertIn('dozerdb-gate-r1-dozerdb-1: exited, exit code 137', text)

    def test_a_stack_row_records_logs_only_of_the_services_the_teardown_records(self):
        project = 'dozerdb-gate-r1'
        names = {service: f'{project}-{service}-1' for service in
                 ('dozerdb', 'prometheus', 'graphite', 'keycloak', 'security-db', 'fixture-runner')}
        docker = Docker(listing='a\nb\nc\nd\ne\nf\n',
                        inspected=[container(name, '2026-11-19T14:00:00Z', service=service)
                                   for service, name in names.items()],
                        logs={name: f'log of {service}\n' for service, name in names.items()})
        context = release_checks.Context(image='dozerdb:lts-local', project=project)
        text = gate.limit_state(300, context, '2026-11-19T15:00:00+00:00', run=docker)
        tailed = [command[-1] for command in docker.commands if command[:2] == ['docker', 'logs']]
        self.assertEqual(tailed, [names['dozerdb'], names['prometheus'], names['graphite']])
        for service in ('keycloak', 'security-db', 'fixture-runner'):
            with self.subTest(service=service):
                self.assertIn(f'{names[service]}: running, exit code 0', text)
                self.assertNotIn(f'log of {service}', text)
        self.assertIn('log of dozerdb', text)

    def test_the_capture_is_redacted_of_the_stack_password_and_secrets(self):
        ps = PS.replace('--image dozerdb:lts-local', '--image dozerdb:lts-local --secret client-secret-1')
        docker = Docker(ps=ps, listing='a\n', inspected=[container('p-dozerdb-1', '2026-11-19T14:00:00Z',
                                                                   service='dozerdb')],
                        logs={'p-dozerdb-1': f'password {gate.smoke.PASSWORD} and client-secret-1\n'})
        context = release_checks.Context(image='dozerdb:lts-local', project='p')
        text = gate.limit_state(300, context, '2026-11-19T15:00:00+00:00', run=docker,
                                secrets=['client-secret-1'])
        self.assertNotIn(gate.smoke.PASSWORD, text)
        self.assertNotIn('client-secret-1', text)
        self.assertIn('password [redacted] and [redacted]', text)
        self.assertIn('--secret [redacted]', text)

    def test_no_container_is_said_plainly(self):
        text = gate.limit_state(300, release_checks.Context(image='dozerdb:lts-local'), '2026-11-19T15:00:00+00:00',
                                run=Docker())
        self.assertIn('no container of this row', text)

    def test_a_failing_listing_is_reported_and_the_capture_goes_on(self):
        def broken(command, **kwargs):
            raise OSError('docker daemon gone')
        text = gate.limit_state(300, release_checks.Context(image='x'), '2026-11-19T15:00:00+00:00', run=broken)
        self.assertIn('unavailable: OSError: docker daemon gone', text)


class EvidenceCommandTests(unittest.TestCase):
    def test_an_identity_command_gets_the_wait_limit(self):
        seen = []

        def run(command, **kwargs):
            seen.append(kwargs['timeout'])
            return subprocess.CompletedProcess(command, 0, 'abc\n', '')
        for value, expected in (({}, 120), ({wait_limit.VARIABLE: '300'}, 300)):
            with self.subTest(limit=value), mock.patch.dict(gate.os.environ, value), \
                    mock.patch.object(gate.subprocess, 'run', run):
                if not value:
                    gate.os.environ.pop(wait_limit.VARIABLE, None)
                self.assertEqual(gate.output_of('git', 'rev-parse', 'HEAD'), 'abc')
                self.assertEqual(seen[-1], expected)


class LimitHitTests(unittest.TestCase):
    """The row that reaches its limit: the state is captured before the stop, and the row says how far it got."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.logs = pathlib.Path(directory.name)

    def test_the_state_is_captured_before_the_stop_and_the_detail_names_the_progress(self):
        order = []

        def run_logged(command, log, timeout, env=None, at_limit=None, quiet=None, watch=None):
            order.append(('run', timeout))
            with log.open('a') as out:
                out.write('PASS docker one: fine\nPASS docker two: fine\n')
            at_limit(mock.Mock(pid=4242))
            order.append('stopped')
            return None

        def limit_state(pid, context, started, run=None, secrets=()):
            order.append(('state', pid, tuple(secrets)))
            return '# state\nprocesses\n'

        check = release_checks.Check('slow', 'a slow check', lambda c: ['true'], True, 100)
        with mock.patch.object(gate, 'run_logged', run_logged), mock.patch.object(gate, 'limit_state', limit_state), \
                contextlib.redirect_stdout(io.StringIO()):
            row = gate.execute(check, release_checks.Context(image='i'), self.logs, factor=1.5,
                               secrets=lambda: ['fixture-secret'])
        self.assertEqual(order, [('run', 150), ('state', 4242, ('fixture-secret',)), 'stopped'])
        self.assertEqual(row.outcome.status, 'FAIL')
        self.assertTrue(row.outcome.detail.startswith(
            'stopped after its time limit of 150 s (100 s x 1.5); 2 PASS, 0 FAIL, 0 SKIP so far, '
            'last: PASS docker two;'),
            row.outcome.detail)
        self.assertEqual(row.limit, 150)
        log = (self.logs / 'slow.log').read_text()
        self.assertIn('# state\nprocesses\n', log)

    def test_a_capture_that_raises_still_stops_the_check_and_is_logged(self):
        started = []

        def at_limit(process):
            started.append(process)
            raise ValueError('not a Docker timestamp')
        log = self.logs / 'hung.log'
        status = gate.run_logged([sys.executable, '-c', 'import time; time.sleep(20)'], log, 0.5, at_limit=at_limit)
        self.assertIsNone(status)
        self.assertIsNotNone(started[0].poll(), 'the check still runs after its limit')
        text = log.read_text()
        self.assertIn('state capture failed', text)
        self.assertIn('ValueError: not a Docker timestamp', text)

    def test_a_row_within_its_limit_records_the_limit(self):
        check = release_checks.Check('quick', 'a quick check', lambda c: [sys.executable, '-c', 'print("RESULT PASS")'],
                                     True, 100)
        with contextlib.redirect_stdout(io.StringIO()):
            row = gate.execute(check, release_checks.Context(), self.logs, factor=2)
        self.assertEqual((row.outcome.status, row.limit), ('PASS', 200))

    def test_the_evidence_holds_each_rows_limit(self):
        rows = [gate.Row('jars', gate.Outcome('PASS'), 1.0, None, None, 300)]
        manifest = mock.Mock(checks={'jars': True}, line='lts', source='release-line.toml', security_acceptance=True,
                             distribution_version='5.26.33-1.2.0')
        with mock.patch.object(gate, 'release_name', lambda m: 'DozerDB'):
            document = gate.evidence_document('r1', manifest, 'img', rows, {}, {})
        self.assertEqual(document['rows'][0]['limit'], 300)


if __name__ == '__main__':
    unittest.main()
