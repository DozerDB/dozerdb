# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The image's Docker defaults (docker/local-package/docker-entrypoint.sh, the section that writes them): the Bolt
shutdown quiet period of 0 s is written only when the operator gives no quiet period, under its name or its deprecated
one, in any form the server reads."""
import os
import pathlib
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
ENTRYPOINT = ROOT / 'docker/local-package/docker-entrypoint.sh'
UTILITIES = ROOT / 'docker/local-package/utilities.sh'
QUIET_PERIOD = 'internal.dbms.bolt.netty_server_shutdown_quiet_period'  # whole seconds
# The deprecated name, which the server migrates to QUIET_PERIOD only when that is not set.
OLDER_NAMES = ('unsupported.dbms.bolt.netty_server_shutdown_quiet_period',)
DEFAULT = QUIET_PERIOD + '=0'


def variable(setting):
    """The NEO4J_* variable of a setting, as the entrypoint maps it: '_' doubled, then '.' to '_'."""
    return 'NEO4J_' + setting.replace('_', '__').replace('.', '_')


def defaults_script():
    """The entrypoint's functions and its section of Docker defaults, as a script of their own."""
    text = ENTRYPOINT.read_text()
    functions = re.findall(r'^function \w+.*?^}\n', text, flags=re.M | re.S)
    start = text.index('debug_msg "Setting docker specific configuration overrides"')
    end = text.index('# set enterprise only docker defaults')
    return '\n'.join(['set -eu', UTILITIES.read_text(), *functions, text[start:end]])


@unittest.skipIf(shutil.which('bash') is None, 'no bash')
class QuietPeriodDefaultTests(unittest.TestCase):

    def setUp(self):
        self.conf = pathlib.Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.conf)

    def defaults(self, conf=None, **variables):
        """Run the section on a configuration folder holding neo4j.conf with the text conf (none when None); the
        resulting neo4j.conf."""
        if conf is not None:
            (self.conf / 'neo4j.conf').write_text(conf)
        environment = {'PATH': os.environ['PATH'], 'NEO4J_CONF': str(self.conf), **variables}
        result = subprocess.run(['bash', '-c', defaults_script()], env=environment, capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        written = self.conf / 'neo4j.conf'
        return written.read_text() if written.is_file() else None

    def test_the_default_is_written_when_no_quiet_period_is_given(self):
        self.assertIn(DEFAULT, self.defaults().splitlines())
        self.assertIn(DEFAULT, self.defaults('server.memory.heap.max_size=1g\n').splitlines())

    def test_a_commented_line_and_another_setting_give_no_quiet_period(self):
        # A longer name is another setting: the one later Neo4j versions give the quiet period, unknown to this line.
        for conf in (f'#{QUIET_PERIOD}=5\n', f'# {OLDER_NAMES[0]}=5\n',
                     'internal.dbms.bolt.netty_server_shutdown_timeout=20s\n', f'{QUIET_PERIOD}_duration=5s\n'):
            with self.subTest(conf=conf):
                self.assertIn(DEFAULT, self.defaults(conf).splitlines())

    def test_a_quiet_period_in_neo4j_conf_is_kept_in_every_form_the_server_reads(self):
        # neo4j.conf is read as Java properties: white space may lead the line and surround '=' or ':', or white
        # space alone may separate the name from its value.
        forms = ('{}=5', '{} = 5', '{}= 5', '{} =5', '  {}=5', '\t{}\t=\t5', '{}:5', '{} : 5', '{} 5')
        for name in (QUIET_PERIOD, *OLDER_NAMES):
            for form in forms:
                conf = 'server.memory.heap.max_size=1g\n' + form.format(name) + '\n'
                with self.subTest(conf=conf):
                    self.assertEqual(self.defaults(conf).count('netty_server_shutdown_quiet_period'), 1)

    def test_a_bare_name_in_neo4j_conf_is_a_quiet_period_given(self):
        # A name with nothing after it is a key with an empty value, as 'name=' is; a default beside it would be a
        # second declaration of the setting.
        for name in (QUIET_PERIOD, *OLDER_NAMES):
            for form in ('{}\n', '  {}\n', '{}\r\n', '{}'):
                conf = 'server.memory.heap.max_size=1g\n' + form.format(name)
                with self.subTest(conf=conf):
                    self.assertEqual(self.defaults(conf).count('netty_server_shutdown_quiet_period'), 1)

    def test_a_quiet_period_given_as_a_variable_under_an_older_name_is_kept(self):
        for name in OLDER_NAMES:
            with self.subTest(name=name):
                written = self.defaults('', **{variable(name): '5'})
                self.assertNotIn('netty_server_shutdown_quiet_period', written)

    def test_an_empty_variable_gives_no_quiet_period(self):
        # The entrypoint writes no setting for a variable without a value.
        written = self.defaults('', **{variable(OLDER_NAMES[0]): ''})
        self.assertIn(DEFAULT, written.splitlines())

    def test_a_neo4j_conf_directory_gets_the_default_unless_it_has_a_quiet_period(self):
        directory = self.conf / 'neo4j.conf'
        for older in (None, *OLDER_NAMES):
            with self.subTest(older=older):
                shutil.rmtree(directory, ignore_errors=True)
                directory.mkdir()
                if older:
                    (directory / older).write_text('5')
                self.defaults()
                if older:
                    self.assertFalse((directory / QUIET_PERIOD).exists())
                else:
                    self.assertEqual((directory / QUIET_PERIOD).read_text(), '0')


if __name__ == '__main__':
    unittest.main()
