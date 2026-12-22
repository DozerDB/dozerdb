# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The test JVM agents of scripts/jvm_agents.py, provided in the head of the chained local repository, on real
directories: a head, a tail and a stand-in for Maven that writes the effective POM and resolves artifacts."""
import contextlib
import io
import pathlib
import sys
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
import jvm_agents  # noqa: E402

MOCKITO = 'org/mockito/mockito-core/5.14.1/mockito-core-5.14.1.jar'
JAMM = 'com/github/jbellis/jamm/0.4.0/jamm-0.4.0.jar'


def effective_pom(arg_lines, properties=()):
    """An effective POM as maven-help-plugin writes it: the agents in the plugins' argLine and in properties."""
    lines = ''.join(f'<argLine>{line}\n  -Xmx2G</argLine>' for line in arg_lines)
    defined = ''.join(f'<agent{index}>{value}</agent{index}>' for index, value in enumerate(properties))
    return ('<?xml version="1.0" encoding="UTF-8"?>\n<project xmlns="http://maven.apache.org/POM/4.0.0">'
            f'<properties>{defined}</properties><build><pluginManagement><plugins><plugin>'
            f'<artifactId>maven-surefire-plugin</artifactId><configuration>{lines}</configuration>'
            '</plugin></plugins></pluginManagement></build></project>')


class Maven:
    """Stands in for Maven: the effective-POM goal writes the given POM to its output; the get goal puts the
    artifact into the head when the remote repositories have it."""

    def __init__(self, head, pom, remote=(), effective_exit=0):
        self.head, self.pom, self.remote, self.effective_exit = head, pom, dict(remote), effective_exit
        self.commands = []

    def command(self, arguments):
        return ['mvnw', *arguments]

    def run(self, command):
        self.commands.append(command)
        if jvm_agents.EFFECTIVE_POM in command:
            output = next(word for word in command if word.startswith('-Doutput='))[len('-Doutput='):]
            if self.effective_exit == 0:
                pathlib.Path(output).write_text(self.pom)
            return self.effective_exit
        if jvm_agents.GET in command:
            artifact = next(word for word in command if word.startswith('-Dartifact='))[len('-Dartifact='):]
            if artifact in self.remote:
                target = self.head / self.remote[artifact]
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(b'downloaded')
                return 0
            return 1
        raise AssertionError(f'unexpected Maven command {command}')

    def gets(self):
        return [command for command in self.commands if jvm_agents.GET in command]


class ProvideTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.head = pathlib.Path(directory.name) / 'checkout/.build-local/m2'
        self.tail = pathlib.Path(directory.name) / 'shared/.build/m2'
        self.head.mkdir(parents=True)
        self.tail.mkdir(parents=True)

    def put(self, repository, path, content=b'agent'):
        (repository / path).parent.mkdir(parents=True, exist_ok=True)
        (repository / path).write_bytes(content)

    def provide(self, maven, options=()):
        jvm_agents.provide(self.head, self.tail, maven.command, list(options), maven.run)

    def test_an_agent_only_in_the_tail_is_put_into_the_head_where_the_test_jvm_looks(self):
        self.put(self.tail, MOCKITO, b'mockito')
        maven = Maven(self.head, effective_pom([f'-javaagent:${{settings.localRepository}}/{MOCKITO}']))
        self.provide(maven)
        self.assertEqual((self.head / MOCKITO).read_bytes(), b'mockito')
        self.assertTrue((self.tail / MOCKITO).is_file(), 'the tail is read only')
        self.assertEqual(maven.gets(), [])
        self.assertEqual(list((self.head / MOCKITO).parent.glob('.*.part')), [])

    def test_an_agent_already_in_the_head_is_left_alone(self):
        self.put(self.head, MOCKITO, b'head')
        self.put(self.tail, MOCKITO, b'tail')
        maven = Maven(self.head, effective_pom([f'-javaagent:${{settings.localRepository}}/{MOCKITO}']))
        self.provide(maven)
        self.assertEqual((self.head / MOCKITO).read_bytes(), b'head')
        self.assertEqual(maven.gets(), [])

    def test_an_agent_in_neither_repository_is_resolved_into_the_head(self):
        maven = Maven(self.head, effective_pom([f'-javaagent:${{settings.localRepository}}/{MOCKITO}=inline']),
                      remote={'org.mockito:mockito-core:5.14.1:jar': MOCKITO})
        self.provide(maven, ['-o', '-pl', 'core', '-Dfoo=1'])
        self.assertEqual((self.head / MOCKITO).read_bytes(), b'downloaded')
        [get] = maven.gets()
        self.assertIn('-Dartifact=org.mockito:mockito-core:5.14.1:jar', get)
        self.assertIn('-o', get)
        self.assertIn('-N', get)
        self.assertNotIn('-pl', get)

    def test_an_agent_that_cannot_be_found_stops_the_run_with_its_path(self):
        maven = Maven(self.head, effective_pom([f'-javaagent:${{settings.localRepository}}/{MOCKITO}']))
        with self.assertRaises(SystemExit) as stopped:
            self.provide(maven)
        self.assertIn(str(self.head / MOCKITO), str(stopped.exception))
        self.assertIn('org.mockito:mockito-core:5.14.1:jar', str(stopped.exception))

    def test_a_missing_agent_outside_the_repository_stops_the_run(self):
        missing = self.head.parent / 'elsewhere/agent.jar'
        maven = Maven(self.head, effective_pom([f'-javaagent:{missing}']))
        with self.assertRaises(SystemExit) as stopped:
            self.provide(maven)
        self.assertIn(str(missing), str(stopped.exception))

    def test_an_absolute_path_into_the_head_is_provided_like_the_expression(self):
        self.put(self.tail, MOCKITO, b'mockito')
        maven = Maven(self.head, effective_pom([f'-javaagent:{self.head / MOCKITO}']))
        self.provide(maven)
        self.assertEqual((self.head / MOCKITO).read_bytes(), b'mockito')

    def test_an_agent_only_defined_in_a_property_is_not_provided(self):
        self.put(self.tail, MOCKITO)
        maven = Maven(self.head, effective_pom([f'-javaagent:${{settings.localRepository}}/{MOCKITO}'],
                                               [f'-javaagent:${{settings.localRepository}}/{JAMM}']))
        self.provide(maven)
        self.assertTrue((self.head / MOCKITO).is_file())
        self.assertFalse((self.head / JAMM).exists())
        self.assertEqual(maven.gets(), [])

    def test_every_agent_of_every_plugin_is_provided(self):
        self.put(self.tail, MOCKITO)
        self.put(self.tail, JAMM)
        maven = Maven(self.head, effective_pom([f'-javaagent:${{settings.localRepository}}/{MOCKITO}',
                                                f'-javaagent:${{settings.localRepository}}/{JAMM} -Dx=1']))
        self.provide(maven)
        self.assertTrue((self.head / MOCKITO).is_file())
        self.assertTrue((self.head / JAMM).is_file())

    def test_the_agents_of_every_project_of_a_reactor_s_effective_pom_are_provided(self):
        self.put(self.tail, MOCKITO)
        self.put(self.tail, JAMM)
        first = effective_pom([f'-javaagent:${{settings.localRepository}}/{MOCKITO}'])
        second = effective_pom([f'-javaagent:${{settings.localRepository}}/{JAMM}'])
        body = lambda pom: pom[pom.index('<project '):]
        reactor = ('<?xml version="1.0" encoding="UTF-8"?>\n<projects>'
                   f'{body(first)}{body(second)}</projects>')
        maven = Maven(self.head, reactor)
        self.provide(maven, ['-pl', 'metrics,query-log', '-am'])
        self.assertTrue((self.head / MOCKITO).is_file())
        self.assertTrue((self.head / JAMM).is_file())

    def test_the_effective_pom_is_that_of_the_caller_s_projects_and_profiles(self):
        maven = Maven(self.head, effective_pom([]))
        self.provide(maven, ['-pl', 'metrics', '-am', '-P', 'x', '-Dy=1'])
        [command] = maven.commands
        self.assertEqual(command[command.index('-pl'):command.index('-pl') + 7],
                         ['-pl', 'metrics', '-am', '-P', 'x', '-Dy=1', jvm_agents.EFFECTIVE_POM])

    def test_an_effective_pom_that_cannot_be_written_stops_the_run(self):
        maven = Maven(self.head, '', effective_exit=1)
        with self.assertRaises(SystemExit) as stopped, contextlib.redirect_stderr(io.StringIO()):
            self.provide(maven)
        self.assertIn('effective POM', str(stopped.exception))

    def test_an_agent_named_by_an_expression_resolved_later_stops_the_run(self):
        maven = Maven(self.head, effective_pom(['-javaagent:@{agent.path}']))
        with self.assertRaises(SystemExit) as stopped:
            self.provide(maven)
        self.assertIn('@{agent.path}', str(stopped.exception))


class CoordinatesTests(unittest.TestCase):
    def test_the_repository_layout_gives_the_coordinates(self):
        self.assertEqual(jvm_agents.coordinates(MOCKITO), 'org.mockito:mockito-core:5.14.1:jar')
        self.assertEqual(jvm_agents.coordinates(JAMM), 'com.github.jbellis:jamm:0.4.0:jar')
        self.assertEqual(jvm_agents.coordinates('org/example/agent/1.0/agent-1.0-shaded.jar'),
                         'org.example:agent:1.0:jar:shaded')

    def test_a_path_outside_the_layout_is_refused(self):
        for path in ('agent.jar', 'org/example/agent/1.0/other-1.0.jar', 'org/example/agent/1.0/agent-1.0x.jar'):
            with self.subTest(path), self.assertRaises(SystemExit):
                jvm_agents.coordinates(path)


if __name__ == '__main__':
    unittest.main()
