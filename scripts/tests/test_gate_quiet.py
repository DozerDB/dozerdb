# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The release gate's quiet-time stop: a row whose output has not grown for the quiet limit is stopped as hung, long
before its total time limit, and every row records the longest time its output stayed quiet."""
import contextlib
import importlib.util
import io
import pathlib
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

TIMED = [check for check in release_checks.CHECKS if isinstance(check, release_checks.Check)]


def check_named(name):
    return next(check for check in release_checks.CHECKS if check.name == name)


class QuietLimitTests(unittest.TestCase):
    def test_the_quiet_limit_is_900_seconds_at_the_default_wait_limit(self):
        self.assertEqual(release_checks.quiet_limit(check_named('recovery'), 1, 120), 900)

    def test_it_is_at_least_twice_the_wait_limit(self):
        # A check may wait the whole limit twice in a row without printing (a stop, then a start).
        self.assertEqual(release_checks.quiet_limit(check_named('recovery'), 1, 500), 1000)

    def test_it_never_falls_below_the_longest_wait_a_check_makes_without_printing(self):
        self.assertGreaterEqual(release_checks.QUIET_FLOOR, release_checks.LONGEST_INNER_WAIT)
        self.assertEqual(release_checks.LONGEST_INNER_WAIT, 600)

    def test_the_time_factor_scales_it(self):
        self.assertEqual(release_checks.quiet_limit(check_named('recovery'), 2, 240), 1800)
        self.assertEqual(release_checks.quiet_limit(check_named('recovery'), 1.5, 180), 1350)
        self.assertEqual(release_checks.quiet_limit(check_named('recovery'), 1.001, 121), 901)

    def test_a_row_whose_script_makes_a_longer_silent_wait_of_its_own_has_its_own_base(self):
        # oidc-fixture.py check waits up to 900 s for its probe and then reports that itself: the gate's quiet stop
        # must not come first.
        fixture = check_named('oidc-fixture')
        self.assertGreater(release_checks.quiet_limit(fixture, 1, 120), 900)
        self.assertEqual(release_checks.quiet_limit(fixture, 2, 240), 2 * release_checks.quiet_limit(fixture, 1, 120))

    def test_a_lane_that_prints_only_at_its_end_is_bounded_by_its_time_limit_alone(self):
        # Its whole run is one quiet time, so a shorter quiet limit would cut the margin its time limit has.
        for name, limit in (('oidc-browser', 2100), ('oidc-lifecycle', 1500)):
            for factor, waits in ((1, 120), (2, 240)):
                with self.subTest(check=name, factor=factor):
                    check = check_named(name)
                    self.assertEqual(check.timeout, limit)
                    self.assertEqual(release_checks.quiet_limit(check, factor, waits), limit * factor)
                    self.assertEqual(release_checks.limit(check, factor), limit * factor)

    def test_the_header_names_the_quiet_limit_of_every_row_that_has_its_own(self):
        self.assertEqual(gate.quiet_note(1, 120),
                         'a row quiet for 900 s is stopped (oidc-fixture 1200 s, oidc-browser 2100 s, '
                         'oidc-lifecycle 1500 s)')
        self.assertEqual(gate.quiet_note(2, 240),
                         'a row quiet for 1800 s is stopped (oidc-fixture 2400 s, oidc-browser 4200 s, '
                         'oidc-lifecycle 3000 s)')

    def test_every_other_row_follows_the_one_rule(self):
        for check in TIMED:
            if check.name not in ('oidc-fixture', 'oidc-browser', 'oidc-lifecycle'):
                with self.subTest(check=check.name):
                    self.assertEqual(release_checks.quiet_limit(check, 1, 120), 900)

    def test_every_row_has_a_measured_quiet_time(self):
        self.assertEqual(set(release_checks.MEASURED_QUIET), {check.name for check in TIMED})

    def test_every_quiet_limit_holds_twice_the_longest_measured_quiet_time(self):
        for check in TIMED:
            with self.subTest(check=check.name):
                self.assertGreaterEqual(release_checks.quiet_limit(check, 1, 120),
                                        2 * release_checks.MEASURED_QUIET[check.name])

    def test_a_row_measured_quiet_for_longer_would_need_its_own_base(self):
        # The margin is what the test above checks, not a property of today's numbers: a row once measured quiet
        # for 500 s would fail it until the row gets a base of its own (Check.quiet).
        slow = release_checks.Check('slow', 'a slow check', lambda c: [], True, 3600)
        self.assertLess(release_checks.quiet_limit(slow, 1, 120), 2 * 500)
        own = release_checks.Check('slow', 'a slow check', lambda c: [], True, 3600, quiet=1000)
        self.assertGreaterEqual(release_checks.quiet_limit(own, 1, 120), 2 * 500)


class QuietWatchTests(unittest.TestCase):
    """The gate looks at a running check's log from time to time; these give it the sizes and the times."""

    def test_the_longest_time_without_growth_is_kept(self):
        watch = gate.QuietWatch(size=10, now=100.0)
        watch.sample(10, 102.0)
        watch.sample(25, 104.0)   # grew: quiet from 100 to 104
        watch.sample(25, 150.0)
        watch.sample(40, 160.0)   # grew: quiet from 104 to 160
        watch.sample(41, 162.0)
        self.assertEqual(watch.longest, 56.0)
        self.assertEqual(watch.quiet_for(165.0), 3.0)

    def test_a_quiet_time_still_going_on_counts_when_the_check_ends(self):
        watch = gate.QuietWatch(size=0, now=0.0)
        watch.sample(5, 2.0)
        watch.end(5, 300.0)
        self.assertEqual(watch.longest, 298.0)

    def test_output_in_the_last_moment_ends_the_last_quiet_time(self):
        watch = gate.QuietWatch(size=0, now=0.0)
        watch.sample(5, 2.0)
        watch.end(9, 30.0)
        self.assertEqual(watch.longest, 28.0)

    def test_a_check_that_never_printed_was_quiet_for_its_whole_run(self):
        watch = gate.QuietWatch(size=0, now=50.0)
        watch.end(0, 62.5)
        self.assertEqual(watch.longest, 12.5)


class QuietStopTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.logs = pathlib.Path(directory.name)

    def test_a_check_gone_quiet_is_stopped_long_before_its_time_limit(self):
        captured = []
        seen = {}
        log = self.logs / 'hung.log'
        child = 'import time; print("PASS docker one: fine", flush=True); time.sleep(60)'
        status = gate.run_logged([sys.executable, '-c', child], log, 60, at_limit=captured.append, quiet=1.0,
                                 watch=seen, sample=0.1)
        self.assertIsNone(status)
        self.assertEqual(seen['stopped'], 'quiet')
        self.assertGreaterEqual(seen['quiet'], 1.0)
        self.assertLess(seen['quiet'], 30)
        self.assertEqual(len(captured), 1, 'the state is captured before the stop, as at the time limit')
        self.assertIsNotNone(captured[0].poll(), 'the check still runs after the quiet stop')

    def test_a_check_that_keeps_printing_is_not_stopped(self):
        seen = {}
        log = self.logs / 'slow.log'
        child = ('import time\n'
                 'for step in range(8):\n'
                 '    print("PASS docker", step, flush=True)\n'
                 '    time.sleep(0.25)\n')
        status = gate.run_logged([sys.executable, '-c', child], log, 60, quiet=1.5, watch=seen, sample=0.05)
        self.assertEqual(status, 0)
        self.assertNotIn('stopped', seen)
        self.assertLess(seen['quiet'], 1.5)
        self.assertGreater(seen['quiet'], 0)

    def test_the_time_limit_still_stops_a_check_that_keeps_printing(self):
        seen = {}
        log = self.logs / 'endless.log'
        child = ('import time\n'
                 'while True:\n'
                 '    print("PASS docker again", flush=True)\n'
                 '    time.sleep(0.1)\n')
        status = gate.run_logged([sys.executable, '-c', child], log, 1.0, quiet=30, watch=seen, sample=0.05)
        self.assertIsNone(status)
        self.assertEqual(seen['stopped'], 'limit')

    def test_a_failed_state_capture_names_the_limit_that_stopped_the_row(self):
        def broken(process):
            raise RuntimeError('docker is gone')

        for stopped, timeout, quiet, words in (('quiet', 60, 0.3, 'quiet limit reached'),
                                               ('limit', 0.3, 60, 'time limit reached')):
            with self.subTest(stopped=stopped):
                seen, log = {}, self.logs / f'{stopped}.log'
                status = gate.run_logged([sys.executable, '-c', 'import time; time.sleep(60)'], log, timeout,
                                         at_limit=broken, quiet=quiet, watch=seen, sample=0.05)
                self.assertIsNone(status)
                self.assertEqual(seen['stopped'], stopped)
                text = log.read_text()
                self.assertIn(f'# {words}: state capture failed', text)
                self.assertIn('RuntimeError: docker is gone', text)
                self.assertEqual(text.count(' limit reached'), 1)

    def test_the_row_says_it_was_stopped_for_being_quiet_and_how_far_it_got(self):
        def run_logged(command, log, timeout, env=None, at_limit=None, quiet=None, watch=None, sample=None):
            self.assertEqual((timeout, quiet), (7200, 1800))
            with log.open('a') as out:
                out.write('PASS docker one: fine\nPASS docker two: fine\n')
            watch.update(stopped='quiet', quiet=1803.2)
            at_limit(mock.Mock(pid=4242))
            return None

        check = release_checks.Check('hung', 'a hung check', lambda c: ['true'], True, 3600)
        with mock.patch.object(gate, 'run_logged', run_logged), \
                mock.patch.object(gate, 'limit_state', lambda *a, **k: '# state\n'), \
                contextlib.redirect_stdout(io.StringIO()):
            row = gate.execute(check, release_checks.Context(image='i'), self.logs, factor=2, waits=240)
        self.assertEqual(row.outcome.status, 'FAIL')
        self.assertEqual(
            row.outcome.detail,
            'stopped after its output was quiet for 1803 s (quiet limit 1800 s, 900 s x 2), 7200 s time limit not '
            'reached; 2 PASS, 0 FAIL, 0 SKIP so far, last: PASS docker two; process and container state in its log')
        self.assertEqual((row.quiet, row.quiet_limit), (1803.2, 1800))
        self.assertIn('# state\n', (self.logs / 'hung.log').read_text())

    def test_a_passing_row_records_its_longest_quiet_time_and_its_quiet_limit(self):
        check = release_checks.Check('quick', 'a quick check', lambda c: [sys.executable, '-c', 'print("RESULT PASS")'],
                                     True, 100)
        with contextlib.redirect_stdout(io.StringIO()):
            row = gate.execute(check, release_checks.Context(), self.logs, factor=1, waits=120)
        self.assertEqual((row.outcome.status, row.quiet_limit), ('PASS', 900))
        self.assertIsInstance(row.quiet, float)
        self.assertLess(row.quiet, 30)

    def test_the_evidence_holds_each_rows_quiet_time_and_quiet_limit(self):
        rows = [gate.Row('recovery', gate.Outcome('PASS'), 600.0, None, None, 3600, 41.26, 900)]
        manifest = mock.Mock(checks={'recovery': True}, line='calendar', source='release-line.toml',
                             security_acceptance=True, distribution_version='2026.11.0-2.0.0')
        with mock.patch.object(gate, 'release_name', lambda m: 'DozerDB'):
            document = gate.evidence_document('r1', manifest, 'img', rows, {}, {})
        self.assertEqual((document['rows'][0]['quiet'], document['rows'][0]['quietLimit']), (41.3, 900))


if __name__ == '__main__':
    unittest.main()
