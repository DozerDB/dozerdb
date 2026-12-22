# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The one wait limit of the packaged checks (scripts/wait_limit.py and scripts/wait_limit.mjs)."""
import json
from pathlib import Path
import shutil
import subprocess
import sys
import unittest

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
import wait_limit  # noqa: E402


class Clock:
    """A clock that moves only when the code under test sleeps."""

    def __init__(self):
        self.now = 1000.0
        self.slept = []

    def __call__(self):
        return self.now

    def sleep(self, seconds):
        self.slept.append(seconds)
        self.now += seconds


class LimitTests(unittest.TestCase):
    def test_the_default_is_120_seconds_and_a_request_gets_half_of_it(self):
        self.assertEqual(wait_limit.seconds(environ={}), 120)
        self.assertEqual(wait_limit.request(environ={}), 60)

    def test_the_environment_raises_it_for_a_slower_host(self):
        environ = {wait_limit.VARIABLE: '300'}
        self.assertEqual(wait_limit.seconds(environ=environ), 300)
        self.assertEqual(wait_limit.request(environ=environ), 150)

    def test_a_fraction_is_accepted(self):
        self.assertEqual(wait_limit.seconds(environ={wait_limit.VARIABLE: '150.5'}), 150.5)
        self.assertEqual(wait_limit.seconds(environ={wait_limit.VARIABLE: ' 200 '}), 200)

    def test_a_limit_below_the_default_is_refused(self):
        # Every wait kept its old value or had one of at most 120 s, and a request one of at most 60 s: a limit of at
        # least 120 s keeps every wait at or above the value it had before.
        for value in ('119.9', '60', '10', '0.5'):
            with self.subTest(value=value), self.assertRaises(wait_limit.LimitError) as raised:
                wait_limit.seconds(environ={wait_limit.VARIABLE: value})
            self.assertIn('at least 120', str(raised.exception))
        self.assertEqual(wait_limit.seconds(environ={wait_limit.VARIABLE: '120'}), 120)

    def test_a_limit_is_a_plain_decimal_number(self):
        for value in ('1_50', '2e2', '+150', '0x96'):
            with self.subTest(value=value), self.assertRaises(wait_limit.LimitError):
                wait_limit.seconds(environ={wait_limit.VARIABLE: value})

    def test_a_wait_that_was_longer_keeps_its_own_value_as_a_minimum(self):
        self.assertEqual(wait_limit.seconds(at_least=240, environ={}), 240)
        self.assertEqual(wait_limit.seconds(at_least=240, environ={wait_limit.VARIABLE: '600'}), 600)
        self.assertEqual(wait_limit.request(at_least=90, environ={}), 90)

    def test_a_value_that_is_not_a_positive_number_stops_with_a_message(self):
        for value in ('', 'soon', '0', '-5', 'nan', 'inf'):
            with self.subTest(value=value), self.assertRaises(wait_limit.LimitError) as raised:
                wait_limit.seconds(environ={wait_limit.VARIABLE: value})
            self.assertIn(wait_limit.VARIABLE, str(raised.exception))
            self.assertIn(repr(value), str(raised.exception))

    def test_a_deadline_is_the_limit_from_now(self):
        clock = Clock()
        self.assertEqual(wait_limit.deadline(clock=clock, environ={}), 1120.0)
        self.assertEqual(wait_limit.deadline(at_least=150, clock=clock, environ={}), 1150.0)


class UntilTests(unittest.TestCase):
    def test_the_probe_value_is_returned_as_soon_as_it_answers(self):
        clock, answers = Clock(), iter([OSError('refused'), OSError('refused'), 'ready'])

        def probe():
            answer = next(answers)
            if isinstance(answer, Exception):
                raise answer
            return answer
        self.assertEqual(wait_limit.until(probe, 'server', clock=clock, sleep=clock.sleep, environ={}), 'ready')
        self.assertEqual(clock.slept, [1.0, 1.0])

    def test_at_the_limit_the_wait_names_what_it_awaited_and_the_last_error(self):
        clock = Clock()

        def probe():
            raise OSError(f'refused at {clock.now:g}')
        with self.assertRaises(wait_limit.NotReady) as raised:
            wait_limit.until(probe, 'DozerDB', at_least=10, interval=50, clock=clock, sleep=clock.sleep,
                             environ={wait_limit.VARIABLE: '120'})
        self.assertEqual(str(raised.exception), 'DozerDB not ready after 120 s: refused at 1120')
        self.assertEqual(clock.slept, [50, 50, 20])

    def test_an_error_outside_the_given_kinds_ends_the_wait_at_once(self):
        clock = Clock()

        def probe():
            raise KeyError('broken probe')
        with self.assertRaises(KeyError):
            wait_limit.until(probe, 'x', errors=(OSError,), clock=clock, sleep=clock.sleep, environ={})
        self.assertEqual(clock.slept, [])


class ScriptTests(unittest.TestCase):
    """The JavaScript probes read the same variable with the same rules."""

    def node(self, environ):
        node = shutil.which('node')
        if not node:
            self.skipTest('node is not on PATH')
        program = ("import { waitLimitSeconds, requestLimitSeconds } from './scripts/wait_limit.mjs';"
                   "try { console.log(JSON.stringify([waitLimitSeconds(), requestLimitSeconds(), "
                   "waitLimitSeconds(240)])); } catch (error) { console.log(JSON.stringify(String(error.message))); }")
        result = subprocess.run([node, '--input-type=module', '-e', program], cwd=SCRIPTS.parent, env=environ,
                                capture_output=True, text=True, check=True)
        return json.loads(result.stdout)

    def test_the_default_and_the_override(self):
        self.assertEqual(self.node({}), [120, 60, 240])
        self.assertEqual(self.node({wait_limit.VARIABLE: '300'}), [300, 150, 300])

    def test_a_value_that_is_not_a_positive_number_stops_with_a_message(self):
        message = self.node({wait_limit.VARIABLE: 'soon'})
        self.assertIn(wait_limit.VARIABLE, message)
        self.assertIn("'soon'", message)

    def test_the_same_values_are_refused_as_in_python(self):
        for value in ('10', '119.9', '1_50', '2e2', '+150', '0x96', ''):
            with self.subTest(value=value):
                self.assertIsInstance(self.node({wait_limit.VARIABLE: value}), str)
        self.assertEqual(self.node({wait_limit.VARIABLE: ' 150.5 '}), [150.5, 75.25, 240])


if __name__ == '__main__':
    unittest.main()
