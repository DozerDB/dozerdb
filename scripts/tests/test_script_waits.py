# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The packaged checks' polling waits and request limits follow the one wait limit (scripts/wait_limit.py): a
slower host raises them all with DOZERDB_WAIT_LIMIT_SECONDS, and a wait that was longer keeps its own value."""
import contextlib
import importlib.util
import io
import os
from pathlib import Path
import subprocess
import sys
import unittest
from unittest import mock

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
import metrics_lifecycle  # noqa: E402
import smoke  # noqa: E402
import wait_limit  # noqa: E402


def load(name, file):
    spec = importlib.util.spec_from_file_location(name, SCRIPTS / file)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


secure = load('secure_connectors_check', 'secure-connectors-check.py')
recovery = load('recovery_check', 'recovery-check.py')
query_log = load('query_log_check', 'query-log-check.py')
cypher_flow = load('cypher_flow', 'cypher-flow.py')
metrics_check = load('metrics_check', 'metrics-check.py')
import oidc_fixture  # noqa: E402
oidc_http = load('oidc_http_check', 'oidc-http-check.py')
oidc_java = load('oidc_java_check', 'oidc-java-check.py')


class Clock:
    """time.monotonic and time.sleep for the code under test: time moves only when it sleeps."""

    def __init__(self):
        self.now = 5000.0

    def __call__(self):
        return self.now

    def sleep(self, seconds):
        self.now += seconds


class WaitTestCase(unittest.TestCase):
    def limit(self, value):
        """Run with the wait limit set to value (None: unset), on a clock that moves only by sleeping."""
        environ = {key: item for key, item in os.environ.items() if key != wait_limit.VARIABLE}
        if value is not None:
            environ[wait_limit.VARIABLE] = str(value)
        patch = mock.patch.dict(os.environ, environ, clear=True)
        patch.start()
        self.addCleanup(patch.stop)
        self.clock = Clock()
        for target, replacement in (('time.monotonic', self.clock), ('time.sleep', self.clock.sleep)):
            patcher = mock.patch(target, replacement)
            patcher.start()
            self.addCleanup(patcher.stop)

    def waited(self, wait, error):
        start = self.clock.now
        with self.assertRaises(error) as raised:
            wait()
        return self.clock.now - start, str(raised.exception)


def refused(*args, **kwargs):
    raise ConnectionRefusedError('refused')


class SmokeServerTests(WaitTestCase):
    def server(self):
        server = object.__new__(smoke.Server)
        server.process, server.work, server.query = None, Path('/work'), refused
        return server

    def test_readiness_waits_the_raised_limit(self):
        self.limit(300)
        waited, _ = self.waited(self.server().wait, RuntimeError)
        self.assertGreaterEqual(waited, 300)
        self.assertLess(waited, 302)

    def test_readiness_keeps_its_longer_150_s_by_default(self):
        self.limit(None)
        waited, _ = self.waited(self.server().wait, RuntimeError)
        self.assertGreaterEqual(waited, 150)
        self.assertLess(waited, 152)

    def test_a_request_gets_half_the_limit(self):
        self.limit(300)
        seen = []

        def urlopen(request, timeout):
            seen.append(timeout)
            raise ConnectionRefusedError('refused')
        server = object.__new__(smoke.Server)
        server.http = 1
        with mock.patch.object(smoke.urllib.request, 'urlopen', urlopen), self.assertRaises(OSError):
            server.request('/')
        self.assertEqual(seen, [150])


class TlsServerTests(WaitTestCase):
    def test_readiness_waits_the_raised_limit(self):
        self.limit(400)
        server = object.__new__(secure.TlsServer)
        server.mode, server.fault_certificate, server.work = 'distribution', False, Path('/work')
        server.process = mock.Mock(poll=lambda: None)
        server.query = refused
        waited, _ = self.waited(server.wait, RuntimeError)
        self.assertGreaterEqual(waited, 400)
        self.assertLess(waited, 401)


class RecoveryContainerTests(WaitTestCase):
    def container(self):
        container = object.__new__(recovery.Container)
        container.name, container.password, container.http = 'dozer-recovery-test', 'pw', 1
        container.logs = lambda: 'still starting'
        return container

    def test_readiness_waits_the_raised_limit(self):
        self.limit(300)
        running = subprocess.CompletedProcess([], 0, 'true\n', '')
        with mock.patch.object(recovery, 'http', refused), \
                mock.patch.object(recovery, 'docker', lambda *a, **k: running):
            waited, message = self.waited(self.container().wait, AssertionError)
        self.assertGreaterEqual(waited, 300)
        self.assertLess(waited, 302)
        self.assertIn('did not become ready', message)

    def test_an_exit_is_awaited_for_the_limit(self):
        self.limit(300)
        seen = []

        def docker(*args, **kwargs):
            seen.append((args, kwargs.get('timeout')))
            return subprocess.CompletedProcess(args, 0, '1\n', '')
        with mock.patch.object(recovery, 'docker', docker):
            self.assertEqual(self.container().exited(), 1)
        self.assertEqual(seen, [(('wait', 'dozer-recovery-test'), 300)])

    def test_the_password_watcher_watches_for_the_limit(self):
        self.limit(None)
        self.assertIn('-lt 2400 ]', recovery.password_watch(wait_limit.seconds()))
        self.assertIn('sleep 0.05', recovery.password_watch(wait_limit.seconds()))


class QueryLogTests(WaitTestCase):
    def test_an_entry_is_awaited_for_the_limit(self):
        self.limit(300)
        log = object.__new__(query_log.QueryLog)
        log.text = lambda: ''
        waited, message = self.waited(lambda: log.await_first('entry', lambda: [], 'the probe', lambda e: True),
                                      AssertionError)
        self.assertGreaterEqual(waited, 300)
        self.assertLess(waited, 301)
        self.assertIn('within 300 s', message)


class FlowTests(WaitTestCase):
    def test_a_status_is_polled_for_the_limit_by_default(self):
        self.limit(300)
        start = self.clock.now
        cypher_flow.poll(lambda: 'offline', lambda status: status == 'online', clock=self.clock,
                         sleep=self.clock.sleep)
        self.assertGreaterEqual(self.clock.now - start, 300)
        self.assertLess(self.clock.now - start, 301)


class LifecycleBoundTests(unittest.TestCase):
    """The metrics lifecycle polls each outcome for its scrape intervals or the given minimum, whichever is longer."""

    def fixture(self, intervals):
        return metrics_lifecycle.Fixture({'created': 'x'}, (), intervals)

    def test_the_minimum_raises_a_short_bound(self):
        checker = metrics_lifecycle.Lifecycle(self.fixture(15), 'db', None, 2, minimum=120)
        self.assertEqual(checker.timeout, 120)

    def test_a_longer_bound_of_scrape_intervals_is_kept(self):
        checker = metrics_lifecycle.Lifecycle(self.fixture(15), 'db', None, 10, minimum=120)
        self.assertEqual(checker.timeout, 150)

    def test_the_flow_passes_the_wait_limit(self):
        with mock.patch.dict(os.environ, {wait_limit.VARIABLE: '300'}), \
                mock.patch.object(metrics_lifecycle, 'prometheus', lambda url: (None, 2.0)), \
                contextlib.redirect_stdout(io.StringIO()):
            checker = cypher_flow.metrics_checker('http://127.0.0.1:1', 'flowtest')
        self.assertEqual(checker.timeout, 300)


def scrape_answer(*samples):
    """Prometheus's answer for the range selector up{instance="dozerdb:2004"}[...]: the raw samples (time, value)."""
    return {'status': 'success', 'data': {'resultType': 'matrix', 'result': [
        {'metric': {'instance': 'dozerdb:2004'}, 'values': [[at, value] for at, value in samples]}] if samples else []}}


SCRAPES = 'up{instance="dozerdb:2004"}[180s]'  # the default 120 s wait limit and a minute


class ScrapeWaitTests(WaitTestCase):
    """After the load the PromQL replay waits for two successful scrapes Prometheus made since, not for a pause."""

    def test_only_successful_scrapes_after_the_start_count(self):
        self.assertFalse(metrics_check.scraped_after(100.0, scrape_answer()))
        self.assertFalse(metrics_check.scraped_after(100.0, scrape_answer((99.0, '1'), (101.0, '1'))))
        # A failed scrape (up 0) advances the scrape time but proves nothing about the samples.
        self.assertFalse(metrics_check.scraped_after(100.0, scrape_answer((101.0, '1'), (103.0, '0'))))
        self.assertTrue(metrics_check.scraped_after(100.0, scrape_answer((99.0, '1'), (101.0, '1'), (103.0, '1'))))

    def test_the_wait_polls_until_the_scrapes_arrive(self):
        self.limit(None)
        answers = iter([scrape_answer((99.0, '1')), scrape_answer((99.0, '1'), (101.0, '1'), (103.0, '0')),
                        scrape_answer((99.0, '1'), (101.0, '1'), (103.0, '0'), (105.0, '1'))])
        asked = []

        def api(path, query):
            asked.append(query)
            if query == 'time()':
                return {'status': 'success', 'data': {'resultType': 'scalar', 'result': [100.0, '100.0']}}
            return next(answers)
        prometheus = mock.Mock(api=api, instance='dozerdb:2004')
        metrics_check.await_scrapes(prometheus)
        self.assertEqual(asked, ['time()'] + [SCRAPES] * 3)

    def test_scrapes_that_never_succeed_fail_at_the_limit(self):
        self.limit(300)
        prometheus = mock.Mock(api=lambda path, query: (
            {'status': 'success', 'data': {'resultType': 'scalar', 'result': [100.0, '100.0']}} if query == 'time()'
            else scrape_answer((101.0, '0'), (103.0, '0'))), instance='dozerdb:2004')
        waited, _ = self.waited(lambda: metrics_check.await_scrapes(prometheus), AssertionError)
        self.assertGreaterEqual(waited, 300)
        self.assertLess(waited, 302)


class OidcReadinessTests(WaitTestCase):
    def test_a_readiness_run_that_times_out_is_retried_within_the_limit(self):
        self.limit(None)
        attempts = []

        def compose(*args, timeout):
            attempts.append(timeout)
            if len(attempts) < 3:
                raise subprocess.TimeoutExpired(['docker', 'compose', 'run'], timeout)
            return ''
        fixture = object.__new__(oidc_fixture.Fixture)
        fixture.compose = compose
        fixture.await_ready()
        self.assertEqual(attempts, [60, 60, 60])

    def test_readiness_ends_at_the_limit_with_its_message(self):
        self.limit(300)

        def compose(*args, timeout):
            raise RuntimeError('docker compose failed')
        fixture = object.__new__(oidc_fixture.Fixture)
        fixture.compose = compose
        waited, message = self.waited(fixture.await_ready, RuntimeError)
        self.assertGreaterEqual(waited, 300)
        self.assertIn('readiness timed out', message)


class OidcHostClientTests(WaitTestCase):
    def requested_timeout(self):
        seen = []

        class Connection:
            def __init__(self, host, port, context=None, timeout=None):
                seen.append(timeout)

            def request(self, *args, **kwargs):
                pass

            def getresponse(self):
                return mock.Mock(status=200, read=lambda size: b'{}', getheaders=lambda: [])

            def close(self):
                pass
        client = object.__new__(oidc_http.Client)
        client.context, client.secrets = None, []
        with mock.patch.object(oidc_http, 'PinnedHttps', Connection):
            client.request('https://db.example:7473', 'GET', '/')
        return seen[0]

    def test_an_http_request_gets_the_request_limit(self):
        self.limit(None)
        self.assertEqual(self.requested_timeout(), 60)
        self.limit(300)
        self.assertEqual(self.requested_timeout(), 150)

    def test_the_java_classpath_build_waits_at_least_its_old_300_seconds(self):
        for value, expected in ((None, 300), (600, 600)):
            self.limit(value)
            calls = []
            with self.subTest(limit=value), mock.patch.object(
                    oidc_java, 'command', lambda argv, timeout=None: calls.append(timeout) or ''):
                oidc_java.build_classpath(Path('/work/classpath.txt'))
                self.assertEqual(calls, [expected])


if __name__ == '__main__':
    unittest.main()
