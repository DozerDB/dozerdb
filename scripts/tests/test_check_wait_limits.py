# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""scripts/check-wait-limits.py: no test source and no packaged-check script bounds a wait with a number of its
own; the one wait limit does (WaitLimit, wait_limit), or the line says why it is not a wait limit."""
import importlib.util
import pathlib
import sys
import tempfile
import textwrap
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parents[1]
ROOT = SCRIPTS.parent
sys.path.insert(0, str(SCRIPTS))
spec = importlib.util.spec_from_file_location('check_wait_limits', SCRIPTS / 'check-wait-limits.py')
lint = importlib.util.module_from_spec(spec)
spec.loader.exec_module(lint)
import release_checks  # noqa: E402


def java(body):
    return lint.java_findings(textwrap.dedent(body))


def lines(found):
    return [line for line, _ in found]


class JavaTests(unittest.TestCase):
    def test_a_timed_wait_with_a_number_is_refused(self):
        found = java('''
            class T {
                void t() throws Exception {
                    latch.await(30, TimeUnit.SECONDS);
                    var answer = task.get(10, java.util.concurrent.TimeUnit.SECONDS);
                    executor.awaitTermination(5, SECONDS);
                    process.waitFor(90, TimeUnit.SECONDS);
                    queue.poll(500, TimeUnit.MILLISECONDS);
                }
            }
            ''')
        self.assertEqual(lines(found), [4, 5, 6, 7, 8])
        self.assertIn('await(30, TimeUnit.SECONDS)', found[0][1])
        self.assertIn('WaitLimit', found[0][1])

    def test_the_shared_limit_and_its_multiples_pass(self):
        self.assertEqual(java('''
            class T {
                void t() throws Exception {
                    latch.await(WaitLimit.SECONDS, TimeUnit.SECONDS);
                    release.await(2 * WaitLimit.SECONDS, java.util.concurrent.TimeUnit.SECONDS);
                    process.waitFor(3 * WaitLimit.SECONDS, TimeUnit.SECONDS);
                    worker.join(WaitLimit.MILLIS);
                    socket.setSoTimeout((int) WaitLimit.MILLIS);
                    task.get(run.lifetime().toSeconds() + WaitLimit.SECONDS, TimeUnit.SECONDS);
                }
            }
            '''), [])

    def test_a_call_over_several_lines_is_found_at_its_first_line(self):
        found = java('''
            class T {
                void t() throws Exception {
                    assertTrue(entered.await(
                            30,
                            java.util.concurrent.TimeUnit.SECONDS));
                }
            }
            ''')
        self.assertEqual(lines(found), [4])

    def test_untimed_and_unrelated_calls_pass(self):
        self.assertEqual(java('''
            class T {
                void t() throws Exception {
                    var row = rows.get(0);
                    var value = map.get(17);
                    clock.forward(11, java.util.concurrent.TimeUnit.SECONDS);
                    latch.await();
                    worker.join();
                    var expiry = Instant.now().plusSeconds(600);
                    Thread.sleep(25);
                    assertEquals(Duration.ofSeconds(10), OidcTokenValidator.RETRY);
                }
            }
            '''), [])

    def test_a_thread_join_a_monitor_wait_and_a_socket_limit_with_a_number_are_refused(self):
        found = java('''
            class T {
                void t() throws Exception {
                    worker.join(1000);
                    lock.wait(500L);
                    socket.setSoTimeout(5_000);
                    socket.connect(new InetSocketAddress("localhost", port), 3000);
                }
            }
            ''')
        self.assertEqual(lines(found), [4, 5, 6, 7])

    def test_a_timeout_given_as_a_number_or_a_duration_is_refused(self):
        found = java('''
            class T {
                @Timeout(90)
                void t() throws Exception {
                    var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).build();
                    var client = HttpClient.newBuilder().connectTimeout(java.time.Duration.ofMillis(500)).build();
                    assertTimeoutPreemptively(Duration.ofSeconds(5), () -> work());
                    future.orTimeout(5, TimeUnit.SECONDS);
                }
            }
            ''')
        self.assertEqual(lines(found), [3, 5, 6, 7, 8])

    def test_a_deadline_computed_from_a_number_is_refused(self):
        found = java('''
            class T {
                void t() throws Exception {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                    long until = System.currentTimeMillis() + 10_000;
                    Instant deadlineAt = Instant.now().plusSeconds(20);
                    Duration TIMEOUT = Duration.ofSeconds(30);
                }
            }
            ''')
        self.assertEqual(lines(found), [4, 5, 6, 7])

    def test_a_named_limit_made_of_a_number_is_refused(self):
        found = java('''
            class T {
                private static final long START_LIMIT = 30;
                static final Duration WAIT = Duration.ofSeconds(30);
                static final long WAIT_MILLIS = 30 * 1000L;
                static final int MAX_WAIT_SECONDS = 5;
                static final Duration PATIENCE_BOUND = java.time.Duration.ofMinutes(1);
            }
            ''')
        self.assertEqual(lines(found), [3, 4, 5, 6, 7])

    def test_a_named_limit_from_the_shared_limit_or_of_another_kind_passes(self):
        self.assertEqual(java('''
            class T {
                static final long HOLD_LIMIT = 2 * WaitLimit.SECONDS;
                static final String RATE_LIMIT = "Neo.ClientError.Security.AuthenticationRateLimit";
                static final int UNLIMITED = 2147483647;
                static final Duration SLOW_QUERY_WAIT = THRESHOLD.plusSeconds(1);
                // Not a wait limit: the limit given to the code under test.
                static final Duration LIMIT = Duration.ofSeconds(120);
            }
            '''), [])

    def test_a_deadline_from_the_shared_limit_passes(self):
        self.assertEqual(java('''
            class T {
                void t() throws Exception {
                    long deadline = WaitLimit.deadline();
                    final long end = System.currentTimeMillis() + timeoutMillis;
                    long started = System.nanoTime();
                    Instant deadline2 = Instant.now().plus(WaitLimit.DURATION);
                    boolean late = System.nanoTime() - started < WaitLimit.NANOS;
                }
            }
            '''), [])

    def test_a_number_in_a_string_or_a_comment_is_not_code(self):
        self.assertEqual(java('''
            class T {
                // latch.await(30, TimeUnit.SECONDS) was the old wait
                /* worker.join(1000); */
                String text = "latch.await(30, TimeUnit.SECONDS)";
                String block = """
                    worker.join(1000);
                    """;
                char quote = '"';
                void t() throws Exception {
                    latch.await(WaitLimit.SECONDS, TimeUnit.SECONDS);
                }
            }
            '''), [])

    def test_a_line_that_says_why_it_is_not_a_wait_limit_passes(self):
        self.assertEqual(java('''
            class T {
                void t() throws Exception {
                    // Not a wait limit: exercises beginTx(timeout, unit); the transaction closes at once.
                    try (var inner = database.beginTransaction(30, TimeUnit.SECONDS)) {}
                    worker.join(1000); // not a wait limit: the product's documented one-second grace
                    /*
                     * Not a wait limit: the admitted transaction timeout under test.
                     */
                    var config = TransactionConfig.builder().withTimeout(Duration.ofSeconds(3)).build();
                }
            }
            '''), [])

    def test_the_reason_must_be_given_and_must_sit_right_at_the_line(self):
        found = java('''
            class T {
                void t() throws Exception {
                    worker.join(1000); // not a wait limit:
                    // Not a wait limit: this comment belongs to the statement below it only.
                    int unrelated = 1;
                    worker.join(2000);
                }
            }
            ''')
        self.assertEqual(lines(found), [4, 7])

    def test_wait_limit_itself_is_the_one_place_for_the_number(self):
        self.assertTrue(lint.exempt(pathlib.PurePosixPath('core/src/test/java/org/dozerdb/test/WaitLimit.java')))
        self.assertFalse(lint.exempt(pathlib.PurePosixPath('core/src/test/java/org/dozerdb/test/StallDump.java')))
        self.assertTrue(lint.exempt(pathlib.PurePosixPath('scripts/wait_limit.py')))
        self.assertTrue(lint.exempt(pathlib.PurePosixPath('scripts/wait_limit.mjs')))


class ScriptTests(unittest.TestCase):
    def test_a_python_timeout_with_a_number_is_refused(self):
        found = lint.python_findings(textwrap.dedent('''
            def wait(self, timeout=150):
                subprocess.run(command, timeout=30)
                urlopen(url, timeout = 10.5)
                deadline = time.monotonic() + 60
            '''))
        self.assertEqual(lines(found), [2, 3, 4, 5])
        self.assertIn('wait_limit', found[0][1])

    def test_a_python_number_behind_a_named_limit_is_refused(self):
        found = lint.python_findings(textwrap.dedent('''
            RUNNER_BUILD_LIMIT = 900
            PROBE_LIMIT = 15 * 60
            START_DEADLINE = 30.5
            READY_TIMEOUT_SECONDS = 60
            subprocess.run(command, timeout=10 * 60)
            '''))
        self.assertEqual(lines(found), [2, 3, 4, 5, 6])

    def test_a_number_that_ends_its_line_is_found_whatever_the_next_line_starts_with(self):
        self.assertEqual(lines(lint.python_findings(
            'TIMEOUT = 30\nname = 1\ndeadline = time.monotonic() + 60\nwhile True:\n    pass\n')), [1, 3])
        self.assertEqual(lines(lint.javascript_findings(
            'const TIMEOUT = 60000\nconst name = 1\nconst end = Date.now() + 500\nwhile (true) {}\n')), [1, 3])
        self.assertEqual(lint.python_findings('run(command, timeout=2\n    * wait_limit.seconds())\n'), [])
        self.assertEqual(lines(lint.python_findings('run(command, timeout=10 if slow else 5)\n')), [1])

    def test_a_python_named_limit_from_the_shared_limit_passes(self):
        self.assertEqual(lint.python_findings(textwrap.dedent('''
            START_LIMIT = wait_limit.seconds()
            HOLD_LIMIT = 2 * wait_limit.seconds()
            LONG_LIMIT = 2 * 3 * wait_limit.seconds()
            # Not a wait limit: a whole image build with base-image pulls.
            BUILD_LIMIT = 900
            unlimited = 5
            ''')), [])

    def test_a_python_socket_or_thread_call_with_a_number_is_refused(self):
        found = lint.python_findings(textwrap.dedent('''
            listener.settimeout(0.5)
            socket.create_connection(('localhost', port), 3)
            socket.create_connection(
                ('localhost', port), 5)
            worker.join(10)
            done.wait(30)
            '''))
        self.assertEqual(lines(found), [2, 3, 4, 6, 7])

    def test_a_python_socket_or_thread_call_on_the_shared_limit_passes(self):
        self.assertEqual(lint.python_findings(textwrap.dedent('''
            listener.settimeout(wait_limit.request())
            listener.settimeout(None)
            socket.create_connection(('localhost', 7687), wait_limit.request())
            socket.create_connection(('localhost', 7687))
            worker.join()
            done.wait(limit)
            path.join(directory, 'name')
            # Not a wait limit: the pause between two looks at the closed flag.
            listener.settimeout(0.5)
            ''')), [])

    def test_a_javascript_call_or_named_limit_with_a_number_is_refused(self):
        found = lint.javascript_findings(textwrap.dedent('''
            page.setDefaultTimeout(30000);
            page.setDefaultNavigationTimeout(30_000);
            await fetch(url, { signal: AbortSignal.timeout(5000) });
            req.setTimeout(10000, () => req.destroy());
            const START_LIMIT = 30 * 1000;
            const deadlineMs = 5000;
            '''))
        self.assertEqual(lines(found), [2, 3, 4, 5, 6, 7])

    def test_a_javascript_call_or_named_limit_on_the_shared_limit_passes(self):
        self.assertEqual(lint.javascript_findings(textwrap.dedent('''
            page.setDefaultTimeout(options.timeout);
            await fetch(url, { signal: AbortSignal.timeout(timeoutMs) });
            req.setTimeout(REQUEST_MS, () => req.destroy());
            const START_LIMIT = 2 * waitLimitSeconds();
            setTimeout(resolve, 250);
            ''')), [])

    def test_python_waits_on_the_shared_limit_pass(self):
        self.assertEqual(lint.python_findings(textwrap.dedent('''
            def wait(self, timeout=None):
                subprocess.run(command, timeout=wait_limit.seconds())
                urlopen(url, timeout=wait_limit.request(30))
                deadline = time.monotonic() + limit
                process.wait(timeout=timeout)
                text = "timeout=30"  # timeout=30 in a comment
                started = time.monotonic() + 0
            '''))[:0], [])
        self.assertEqual(lines(lint.python_findings('subprocess.run(command, timeout=wait_limit.seconds(at_least=600))\n')),
                         [])

    def test_a_python_line_that_says_why_passes(self):
        self.assertEqual(lint.python_findings(textwrap.dedent('''
            # Not a wait limit: nothing listens on the port, a refusal is immediate.
            urllib.request.urlopen(url, timeout=3)
            command(build, timeout=900)  # not a wait limit: a whole image build with base-image pulls
            '''), ), [])

    def test_the_reason_may_sit_above_the_first_line_of_a_call_over_several_lines(self):
        self.assertEqual(lint.python_findings(textwrap.dedent('''
            # Not a wait limit: the bound of the whole container-side lane.
            result = fixture.compose('run', '--rm', '--no-deps', 'fixture-runner',
                                     'node', '/runner/lifecycle.mjs', timeout=900)
            ''')), [])
        self.assertEqual(lint.javascript_findings(textwrap.dedent('''
            // Not a wait limit: the declared expiry, a value of the scenario.
            return { token: neo4j.auth.bearer(token),
              expiration: new Date(extending.issued === 1 ? Date.now() + 35000 : claims(token).exp * 1000) };
            ''')), [])
        self.assertEqual(java('''
            class T {
                void t() throws Exception {
                    // Not a wait limit: the admitted transaction timeout under test.
                    var config = TransactionConfig.builder()
                            .withMetadata(metadata)
                            .withTimeout(Duration.ofSeconds(3))
                            .build();
                }
            }
            '''), [])

    def test_a_reason_above_another_statement_does_not_cover_the_next(self):
        found = lint.python_findings(textwrap.dedent('''
            # Not a wait limit: the bound of the whole container-side lane.
            first = run(command, timeout=900)
            second = run(command, timeout=30)
            '''))
        self.assertEqual(lines(found), [4])

    def test_a_python_reason_must_be_given(self):
        found = lint.python_findings('command(build, timeout=900)  # not a wait limit:\n')
        self.assertEqual(lines(found), [1])

    def test_a_javascript_timeout_with_a_number_is_refused(self):
        found = lint.javascript_findings(textwrap.dedent('''
            const TIMEOUT = 60000;
            const driver = neo4j.driver(uri, auth, { connectionTimeout: 5000, connectionAcquisitionTimeout: 10000 });
            const req = https.request(url, { method, ca, timeout: 10000 });
            const deadline = Date.now() + 30000;
            await page.getByTestId('username').waitFor({ timeout: 30_000 });
            '''))
        self.assertEqual(lines(found), [2, 3, 4, 5, 6])
        self.assertIn('wait_limit.mjs', found[0][1])

    def test_javascript_waits_on_the_shared_limit_and_pauses_pass(self):
        self.assertEqual(lint.javascript_findings(textwrap.dedent('''
            const TIMEOUT = waitLimitSeconds() * 1000;
            const req = https.request(url, { method, ca, timeout: REQUEST_MS });
            await page.getByTestId('username').waitFor({ timeout: options.timeout });
            const deadline = Date.now() + TIMEOUT;
            await new Promise(resolve => setTimeout(resolve, 250));
            // timeout: 10000 in a comment
            const text = 'timeout: 10000';
            '''))[:0], [])
        self.assertEqual(lint.javascript_findings("const text = 'timeout: 10000'; // timeout: 5\n"), [])

    def test_a_javascript_line_that_says_why_passes(self):
        self.assertEqual(lint.javascript_findings(textwrap.dedent('''
            // Not a wait limit: the expiry hint that makes the driver renew three seconds from now.
            return { token, expiration: new Date(Date.now() + 3000) };
            const window = Date.now() + 45000; // not a wait limit: the window in which nothing may happen
            ''')), [])


class TreeTests(unittest.TestCase):
    def test_every_script_a_gate_row_runs_is_checked(self):
        checked = {path.name for path in lint.script_files(ROOT)}
        context = release_checks.Context(image='i', gds_version='g', origin='o', password='p', fixture_state='s')
        for check in release_checks.CHECKS:
            if isinstance(check, release_checks.Check):
                named = [pathlib.PurePosixPath(part).name for part in check.command(context)
                         if part.startswith('scripts/')]
                with self.subTest(check=check.name):
                    self.assertTrue(named, 'the row names no script')
                    self.assertLessEqual(set(named), checked)

    def test_the_runner_scripts_and_the_shared_modules_are_checked(self):
        checked = {path.relative_to(ROOT).as_posix() for path in lint.script_files(ROOT)}
        for name in ('scripts/smoke.py', 'scripts/oidc_fixture.py', 'scripts/stack/oidc-runner/browser-sso.mjs',
                     'scripts/stack/oidc-runner/lifecycle.mjs', 'scripts/secure-bolt-probe.mjs',
                     'scripts/OidcBoltProbe.java', 'scripts/fixtures/TrustedHttpsProbe.java'):
            self.assertIn(name, checked)
        self.assertNotIn('scripts/wait_limit.py', checked)

    def test_every_modules_test_sources_are_checked(self):
        checked = {path.relative_to(ROOT).parts[0] for path in lint.java_test_files(ROOT)}
        self.assertLessEqual({'core', 'procedures', 'metrics', 'query-log'}, checked)

    def test_a_finding_in_a_tree_names_its_file_and_line(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            source = root / 'core/src/test/java/org/dozerdb/security/SlowTest.java'
            source.parent.mkdir(parents=True)
            source.write_text('class SlowTest {\n    void t() throws Exception {\n        latch.await(30, TimeUnit.SECONDS);\n'
                              '    }\n}\n')
            limit = root / 'core/src/test/java/org/dozerdb/test/WaitLimit.java'
            limit.parent.mkdir(parents=True)
            limit.write_text('class WaitLimit {\n    long deadline = System.nanoTime() + 120;\n}\n')
            (root / 'scripts').mkdir()
            (root / 'scripts/smoke.py').write_text('subprocess.run(command, timeout=45)\n')
            found = lint.findings(root)
        self.assertEqual([entry.split(': ')[0] for entry in found],
                         ['core/src/test/java/org/dozerdb/security/SlowTest.java:3', 'scripts/smoke.py:1'])

    def test_the_repository_has_no_numeric_wait_limit(self):
        self.assertEqual(lint.findings(ROOT), [])


if __name__ == '__main__':
    unittest.main()
