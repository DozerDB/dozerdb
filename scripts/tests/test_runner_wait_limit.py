# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The OIDC runner's container-side scripts wait on the run's wait limit: the runner image carries the wait-limit
module, Compose hands the container the variable, and the fixture's own three bounds keep their values."""
import pathlib
import re
import subprocess
import sys
import unittest
import unittest.mock

SCRIPTS = pathlib.Path(__file__).resolve().parents[1]
RUNNER = SCRIPTS / 'stack/oidc-runner'
sys.path.insert(0, str(SCRIPTS))
import oidc_fixture  # noqa: E402
import wait_limit  # noqa: E402


class RunnerWaitLimitTests(unittest.TestCase):
    def test_the_runner_image_carries_the_same_wait_limit_module(self):
        # The image is built from the runner's directory alone, so the module is copied there; the two must not drift.
        self.assertEqual((RUNNER / 'wait_limit.mjs').read_bytes(), (SCRIPTS / 'wait_limit.mjs').read_bytes())
        self.assertIn('COPY *.mjs ./', (RUNNER / 'Dockerfile').read_text())

    def test_compose_hands_the_runner_the_wait_limit_of_the_run(self):
        compose = (SCRIPTS / 'stack/compose.yaml').read_text()
        runner = compose[compose.index('  fixture-runner:'):compose.index('\nvolumes:')]
        self.assertIn(f'{wait_limit.VARIABLE}: ${{OIDC_WAIT_LIMIT_SECONDS:-{wait_limit.DEFAULT}}}', runner)

    def test_the_fixture_hands_compose_the_wait_limit_of_the_run(self):
        fixture = oidc_fixture.Fixture.__new__(oidc_fixture.Fixture)
        fixture.directory = pathlib.Path('/state')
        fixture.config = {'owner': 'o', 'image': 'i', 'runner': 'r', 'keycloakPlatform': 'sha256:0',
                          'platform': 'linux/amd64', 'idpHost': 'idp', 'dbHost': 'db', 'idpPort': 1, 'httpsPort': 2,
                          'boltPort': 3, 'idpOrigin': 'https://idp:1', 'native': {'admin': 'a'}}
        with unittest.mock.patch.dict('os.environ', {wait_limit.VARIABLE: '300'}):
            self.assertEqual(fixture.environment()['OIDC_WAIT_LIMIT_SECONDS'], '300')
        with unittest.mock.patch.dict('os.environ'):
            __import__('os').environ.pop(wait_limit.VARIABLE, None)
            self.assertEqual(fixture.environment()['OIDC_WAIT_LIMIT_SECONDS'], '120')
        with unittest.mock.patch.dict('os.environ', {wait_limit.VARIABLE: '10'}), \
                self.assertRaises(wait_limit.LimitError):
            fixture.environment()

    def test_the_runner_copy_reads_the_variable_as_the_host_module_does(self):
        script = ("import { waitLimitSeconds, requestLimitSeconds } from './wait_limit.mjs';"
                  'console.log(waitLimitSeconds(), requestLimitSeconds());')
        for value, expected in ((None, '120 60'), ('300', '300 150')):
            environment = {'PATH': __import__('os').environ['PATH']}
            if value:
                environment[wait_limit.VARIABLE] = value
            result = subprocess.run(['node', '--input-type=module', '-e', script], cwd=RUNNER, env=environment,
                                    capture_output=True, text=True, timeout=wait_limit.seconds())
            with self.subTest(value=value):
                self.assertEqual((result.returncode, result.stdout.strip()), (0, expected), result.stderr)

    def test_the_browser_lane_waits_on_the_wait_limit(self):
        lane = (RUNNER / 'browser-sso.mjs').read_text()
        self.assertIn('const TIMEOUT = waitLimitSeconds() * 1000;', lane)
        self.assertIn('const REQUEST = requestLimitSeconds() * 1000;', lane)
        self.assertIsNone(re.search(r"waitFor\([^\n]*,\s*\d{4,}\)", lane), 'a wait with a number of its own')

    def test_the_probes_take_the_request_limit_for_requests_and_connects(self):
        for name in ('probe.mjs', 'lifecycle.mjs'):
            with self.subTest(script=name):
                text = (RUNNER / name).read_text()
                self.assertIn('const REQUEST = requestLimitSeconds() * 1000;', text)
                self.assertIn('connectionTimeout: REQUEST, connectionAcquisitionTimeout: REQUEST + 5000', text)
                self.assertIn('timeout: REQUEST,', text)

    def test_the_fixtures_own_bounds_keep_their_values(self):
        self.assertEqual((oidc_fixture.RUNNER_BUILD_LIMIT, oidc_fixture.PREPARE_LIMIT, oidc_fixture.PROBE_LIMIT),
                         (900, 120, 900))


if __name__ == '__main__':
    unittest.main()
