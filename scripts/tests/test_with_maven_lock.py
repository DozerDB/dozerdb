# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The Maven command line and the checkout's lock of scripts/with-maven-lock.py."""
import contextlib
import fcntl
import importlib.util
import io
import json
import pathlib
import sys
import tempfile
import threading
import time
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parents[1]
ROOT = SCRIPTS.parent
sys.path.insert(0, str(SCRIPTS))  # with-maven-lock.py finds the checkout's own directory through the module beside it
import checkout  # noqa: E402

spec = importlib.util.spec_from_file_location('with_maven_lock', SCRIPTS / 'with-maven-lock.py')
maven = importlib.util.module_from_spec(spec)
spec.loader.exec_module(maven)


def held_elsewhere(path):
    """Whether another open file holds the lock on path."""
    with path.open('a') as other:
        try:
            fcntl.flock(other, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return True
        return False


class CommandTests(unittest.TestCase):
    def test_the_shared_repository_is_used_with_locks_that_hold_between_processes(self):
        root = pathlib.Path('/checkout')
        command = maven.command(root, ['-pl', 'core', '-am', 'verify'])
        self.assertEqual(command[:3], ['/checkout/mvnw', '-B', '-Dmaven.repo.local=/checkout/.build/m2'])
        self.assertIn('-Daether.syncContext.named.factory=file-lock', command)
        self.assertIn('-Daether.syncContext.named.nameMapper=file-gav', command)
        self.assertEqual(command[-4:], ['-pl', 'core', '-am', 'verify'])

    def test_a_caller_s_options_come_last_so_that_they_win(self):
        command = maven.command(pathlib.Path('/checkout'), ['-Dmaven.repo.local=/elsewhere'])
        self.assertGreater(command.index('-Dmaven.repo.local=/elsewhere'),
                           command.index('-Dmaven.repo.local=/checkout/.build/m2'))

    def test_a_run_waits_for_a_download_of_another_process_instead_of_failing(self):
        command = maven.command(pathlib.Path('/checkout'), [])
        waits = [option for option in command if option.startswith('-Daether.syncContext.named.time=')]
        self.assertEqual(len(waits), 1)
        self.assertGreaterEqual(int(waits[0].split('=')[1]), 300)

    def test_the_checkout_s_own_repository_comes_first_and_the_shared_one_is_read_behind_it(self):
        root = pathlib.Path('/checkout')
        command = maven.command(root, ['-pl', 'plugin', '-am', 'install'], pathlib.Path('/checkout/.build-local/m2'))
        self.assertEqual(command[:4], ['/checkout/mvnw', '-B', '-Dmaven.repo.local=/checkout/.build-local/m2',
                                       '-Dmaven.repo.local.tail=/checkout/.build/m2'])
        self.assertEqual(command[-4:], ['-pl', 'plugin', '-am', 'install'])

    def test_without_the_checkout_s_repository_nothing_is_read_behind_the_shared_one(self):
        command = maven.command(pathlib.Path('/checkout'), ['verify'])
        self.assertFalse([option for option in command if option.startswith('-Dmaven.repo.local.tail=')])


def maven_commands():
    """Every Maven command line of the Nx targets and of the shell scripts, as (where, words)."""
    found = []
    for project in sorted(ROOT.glob('*/project.json')):
        for name, target in json.loads(project.read_text()).get('targets', {}).items():
            line = target.get('options', {}).get('command', '')
            if 'scripts/maven.sh' in line:
                found.append((f'{project.parent.name}:{name}', line.split()))
    for script in sorted(SCRIPTS.glob('*.sh')):
        for line in script.read_text().splitlines():
            if 'scripts/maven.sh' in line and not line.lstrip().startswith(('#', 'exec ')):
                found.append((script.name, line.replace('"', '').split()))
    return found


class OwnRepositoryCallerTests(unittest.TestCase):
    """Who installs DozerDB artifacts, and who packages one from a repository, does so in the checkout's own
    repository."""

    def test_every_install_goes_to_the_checkout_s_own_repository(self):
        commands = maven_commands()
        self.assertTrue(commands)
        for where, words in commands:
            if 'install' in words:
                maven = next(index for index, word in enumerate(words) if word.endswith('scripts/maven.sh'))
                self.assertEqual(words[maven + 1], '--checkout-repository',
                                 f'{where} installs into the shared repository')

    def test_the_plugin_build_takes_the_browser_from_and_installs_core_into_the_checkout_s_repository(self):
        builds = dict(maven_commands())
        words = builds['plugin:build']
        self.assertEqual(words[1], '--checkout-repository')
        self.assertIn('install', words)
        for where in ('native-checkpoint.sh', 'check-rebuild.sh'):
            plugin = [words for script, words in maven_commands() if script == where and 'plugin' in words]
            self.assertTrue(plugin, where)
            self.assertTrue(all('--checkout-repository' in words for words in plugin), where)

class LockTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.lock = pathlib.Path(directory.name) / 'maven.lock'
        self.transition = pathlib.Path(directory.name) / 'shared-maven.lock'

    def test_the_lock_belongs_to_the_checkout_not_to_the_shared_build_directory(self):
        lock = checkout.local(maven.LOCK)
        self.assertEqual(lock, checkout.LOCAL / 'maven.lock')
        self.assertNotIn('.build', lock.relative_to(checkout.ROOT).parts)

    def test_the_lock_is_held_while_maven_runs_and_released_afterwards(self):
        seen = []

        def run(command):
            seen.append((command, held_elsewhere(self.lock)))
            return 7

        self.assertEqual(maven.main(['verify'], lock=self.lock, transition=self.transition, run=run), 7)
        self.assertEqual(len(seen), 1)
        self.assertTrue(seen[0][1], 'Maven ran without the lock')
        self.assertEqual(seen[0][0][-1], 'verify')
        self.assertFalse(held_elsewhere(self.lock))

    def test_a_second_run_in_the_checkout_says_that_it_waits_and_then_runs(self):
        release = threading.Event()
        holding = threading.Event()

        def first():
            with checkout.exclusive(self.lock):
                holding.set()
                release.wait(5)

        thread = threading.Thread(target=first)
        thread.start()
        self.addCleanup(thread.join)
        self.assertTrue(holding.wait(5))
        messages = []

        def announce(message):
            messages.append(message)
            release.set()

        started = time.monotonic()
        with checkout.exclusive(self.lock, announce):
            self.assertTrue(held_elsewhere(self.lock))
        self.assertLess(time.monotonic() - started, 5)
        self.assertEqual(len(messages), 1)
        self.assertIn(str(self.lock), messages[0])

    def test_a_free_lock_is_taken_without_a_message(self):
        messages = []
        with checkout.exclusive(self.lock, messages.append):
            pass
        self.assertEqual(messages, [])

    def test_a_lock_that_cannot_be_opened_stops_the_run_before_maven(self):
        ran = []
        with self.assertRaises(OSError), contextlib.redirect_stderr(io.StringIO()):
            maven.main(['verify'], lock=self.lock.parent / 'missing' / 'maven.lock', transition=self.transition,
                       run=ran.append)
        self.assertEqual(ran, [])



class OwnRepositoryTests(unittest.TestCase):
    """What DozerDB builds and installs itself goes into the checkout's own repository, so that a build never packages
    another checkout's artifact; what Maven downloads is read from the shared one."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.directory = pathlib.Path(directory.name)

    def run_main(self, arguments, **options):
        seen = []
        options.setdefault('agents', lambda *provided: None)
        maven.main(arguments, lock=self.directory / 'maven.lock', transition=self.directory / 'shared-maven.lock',
                   run=seen.append, **options)
        return seen[0]

    def test_the_option_selects_the_checkout_s_repository_and_is_not_passed_to_maven(self):
        own = self.directory / 'm2'
        command = self.run_main(['--checkout-repository', '-f', 'browser/pom.xml', 'install'], repository=own)
        self.assertIn(f'-Dmaven.repo.local={own}', command)
        self.assertIn(f'-Dmaven.repo.local.tail={checkout.ROOT / ".build/m2"}', command)
        self.assertNotIn('--checkout-repository', command)
        self.assertEqual(command[-3:], ['-f', 'browser/pom.xml', 'install'])

    def test_an_install_into_the_shared_repository_is_refused_before_maven(self):
        for goals in (['-pl', 'core', '-am', 'install'], ['clean', 'deploy'], ['install:install-file', '-Dfile=x.jar'],
                      ['install:install'], ['deploy:deploy-file'], ['-q', '--checkout-repository', 'install'],
                      ['org.apache.maven.plugins:maven-install-plugin:3.1.1:install'], ['-pl', 'core', 'install']):
            with self.subTest(goals), self.assertRaises(SystemExit) as refused:
                self.run_main(goals)
            self.assertIn('--checkout-repository', str(refused.exception))

    def test_an_install_into_the_checkout_s_repository_and_other_goals_run(self):
        self.assertEqual(self.run_main(['--checkout-repository', 'install'], repository=self.directory / 'm2')[-1],
                         'install')
        self.assertEqual(self.run_main(['-Dinstall=1', 'verify'])[-1], 'verify')

    def test_an_option_s_value_or_another_goal_of_the_install_plugin_is_not_an_install(self):
        for arguments in (['-pl', 'installer', 'verify'], ['-P', 'deploy-profile', 'package'], ['install:help'],
                          ['-rf', ':deployment', 'verify'], ['-f', 'install/pom.xml', 'verify'],
                          ['-D', 'install=1', 'verify'], ['--projects', 'deploy', 'verify'],
                          ['-T', '4', '-s', 'install.xml', 'package']):
            with self.subTest(arguments):
                self.assertEqual(self.run_main(arguments)[-len(arguments):], arguments)

    def test_the_repository_is_the_checkout_s_own_build_directory(self):
        self.assertEqual(checkout.local(maven.OWN_REPOSITORY), checkout.LOCAL / 'm2')

    def test_a_run_without_the_option_uses_the_shared_repository_alone(self):
        command = self.run_main(['verify'])
        self.assertIn(f'-Dmaven.repo.local={checkout.ROOT / ".build/m2"}', command)
        self.assertFalse([option for option in command if option.startswith('-Dmaven.repo.local.tail=')])

class TestAgentTests(unittest.TestCase):
    """On the checkout's own repository, the test JVM agents the parent POM loads from it are provided before
    Maven runs (scripts/jvm_agents.py), unless the run skips the tests."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.directory = pathlib.Path(directory.name)
        self.own = self.directory / 'm2'

    def run_main(self, arguments):
        events = []

        def agents(head, tail, command, options, run):
            events.append(('agents', head, tail, command(['goal']), options, held_elsewhere(self.directory / 'lock')))

        maven.main(arguments, lock=self.directory / 'lock', transition=self.directory / 'transition',
                   repository=self.own, run=lambda command: events.append(('maven', command)) or 0, agents=agents)
        return events

    def test_agents_are_provided_in_the_checkout_s_repository_under_the_lock_before_maven_runs(self):
        events = self.run_main(['--checkout-repository', '-pl', 'metrics', '-am', '-Dx=1', 'verify'])
        self.assertEqual([event[0] for event in events], ['agents', 'maven'])
        _, head, tail, command, options, locked = events[0]
        self.assertEqual((head, tail), (self.own, checkout.ROOT / '.build/m2'))
        self.assertIn(f'-Dmaven.repo.local={self.own}', command)
        self.assertIn(f'-Dmaven.repo.local.tail={tail}', command)
        self.assertEqual(command[-1], 'goal')
        self.assertEqual(options, ['-pl', 'metrics', '-am', '-Dx=1'])
        self.assertTrue(locked, 'the agents were provided without the checkout\'s lock')

    def test_a_run_on_the_shared_repository_needs_no_agent_provided(self):
        self.assertEqual([event[0] for event in self.run_main(['-pl', 'core', 'verify'])], ['maven'])

    def test_a_run_that_skips_the_tests_starts_no_test_jvm_and_provides_none(self):
        for skip in (['-DskipTests'], ['-DskipTests=true'], ['-Dmaven.test.skip'], ['-D', 'skipTests'],
                     ['-Dmaven.test.skip=TRUE']):
            with self.subTest(skip):
                events = self.run_main(['--checkout-repository', '-pl', 'plugin', '-am', 'install', *skip])
                self.assertEqual([event[0] for event in events], ['maven'])

    def test_a_run_that_keeps_the_tests_provides_the_agents(self):
        for keep in (['-DskipTests=false'], ['-DskipITs'], ['-Dtest=SomeTest'], ['-pl', 'skipTests']):
            with self.subTest(keep):
                events = self.run_main(['--checkout-repository', 'verify', *keep])
                self.assertEqual([event[0] for event in events], ['agents', 'maven'])

    def test_an_agent_that_cannot_be_provided_stops_the_run_before_maven(self):
        ran = []

        def agents(*provided):
            raise SystemExit('The test JVM agent is missing')

        with self.assertRaises(SystemExit):
            maven.main(['--checkout-repository', 'verify'], lock=self.directory / 'lock',
                       transition=self.directory / 'transition', repository=self.own, run=ran.append, agents=agents)
        self.assertEqual(ran, [])


def shared_elsewhere(path):
    """Whether another open file can take the shared lock on path."""
    with path.open('a') as other:
        try:
            fcntl.flock(other, fcntl.LOCK_SH | fcntl.LOCK_NB)
        except BlockingIOError:
            return False
        return True


class TransitionLockTests(unittest.TestCase):
    """Checkouts that still run the earlier script take the machine-wide .build/maven.lock exclusively and write the
    shared repository without the resolver's file locks; a run takes that lock shared, so it waits for them and they
    wait for it, while runs of this script in different checkouts still run beside each other."""

    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.lock = pathlib.Path(directory.name) / 'maven.lock'
        self.transition = pathlib.Path(directory.name) / 'shared-maven.lock'

    def test_the_lock_is_the_machine_wide_one_of_the_shared_build_directory(self):
        self.assertEqual(maven.TRANSITION, checkout.ROOT / '.build' / 'maven.lock')

    def test_maven_runs_while_the_machine_wide_lock_is_held_shared_and_excludes_an_exclusive_holder(self):
        seen = []

        def run(command):
            seen.append((held_elsewhere(self.transition), shared_elsewhere(self.transition)))
            return 0

        self.assertEqual(maven.main(['verify'], lock=self.lock, transition=self.transition, run=run), 0)
        self.assertEqual(seen, [(True, True)], 'an earlier-script run could have written the repository meanwhile')
        self.assertFalse(held_elsewhere(self.transition))

    def test_a_run_waits_for_an_earlier_script_run_and_says_so(self):
        release = threading.Event()
        holding = threading.Event()

        def earlier():
            with self.transition.open('a') as lock:
                fcntl.flock(lock, fcntl.LOCK_EX)
                holding.set()
                release.wait(5)

        thread = threading.Thread(target=earlier)
        thread.start()
        self.addCleanup(thread.join)
        self.assertTrue(holding.wait(5))
        ran = []
        messages = io.StringIO()
        waiter = threading.Thread(target=lambda: ran.append(
            maven.main(['verify'], lock=self.lock, transition=self.transition, run=lambda command: 0)))
        with contextlib.redirect_stderr(messages):
            waiter.start()
            time.sleep(0.5)
            self.assertEqual(ran, [], 'Maven ran while an earlier-script run held the machine-wide lock')
            release.set()
            waiter.join(5)
        self.assertEqual(ran, [0])
        self.assertIn(str(self.transition), messages.getvalue())

    def test_runs_of_this_script_in_different_checkouts_do_not_wait_for_each_other(self):
        with self.transition.open('a') as other:
            fcntl.flock(other, fcntl.LOCK_SH)
            ran = []
            maven.main(['verify'], lock=self.lock, transition=self.transition, run=ran.append)
        self.assertEqual(len(ran), 1)


if __name__ == '__main__':
    unittest.main()
