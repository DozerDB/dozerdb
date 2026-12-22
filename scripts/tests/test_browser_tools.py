# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The Yarn command line of scripts/browser.sh."""
import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parents[1]
ROOT = SCRIPTS.parent
# Stands for Node: answers the two version checks and prints the arguments Yarn would get, one per line.
NODE = '''#!/bin/sh
if [ "$1" = --version ]; then echo v16.10.0; exit 0; fi
shift
if [ "$1" = --version ]; then echo 1.22.22; exit 0; fi
printf '%s\\n' "$@"
'''


class YarnCommandTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.node = pathlib.Path(directory.name) / 'node'
        self.node.write_text(NODE)
        self.node.chmod(0o755)
        self.yarn = pathlib.Path(directory.name) / 'yarn.js'
        self.yarn.write_text('')

    def arguments(self, *arguments):
        result = subprocess.run([str(SCRIPTS / 'browser.sh'), *arguments], capture_output=True, text=True, check=True,
                                env={**os.environ, 'BROWSER_NODE': str(self.node), 'BROWSER_YARN': str(self.yarn)})
        return result.stdout.splitlines()

    def test_an_install_takes_turns_with_the_installs_of_other_checkouts(self):
        # Yarn's package cache belongs to the user, not to a checkout; installs at the same time corrupt it.
        self.assertEqual(self.arguments('install', '--frozen-lockfile'),
                         ['--mutex', f'file:{ROOT}/.build/browser-install.mutex', 'install', '--frozen-lockfile'])

    def test_no_other_command_waits_for_another_checkout(self):
        self.assertEqual(self.arguments('build'), ['build'])
        self.assertEqual(self.arguments('jest', '--runInBand', '--ci'), ['jest', '--runInBand', '--ci'])



class BrowserJarTests(unittest.TestCase):
    """scripts/browser-jar.sh installs the Browser JAR into the checkout's own Maven repository: the plugin and the
    archives of this checkout take it from there, never one another checkout installed meanwhile."""

    def test_the_jar_is_installed_into_the_checkout_s_own_repository(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            (root / 'scripts').mkdir()
            shutil.copy2(SCRIPTS / 'browser-jar.sh', root / 'scripts')
            calls = root / 'calls'
            for name in ('browser.sh', 'maven.sh'):
                fake = root / 'scripts' / name
                fake.write_text(f'#!/bin/sh\necho "{name} $*" >> "{calls}"\n')
                fake.chmod(0o755)
            subprocess.run([str(root / 'scripts/browser-jar.sh')], check=True, capture_output=True)
            self.assertEqual(calls.read_text().splitlines(), [
                'browser.sh prepare-jar',
                f'maven.sh --checkout-repository -f {root}/browser/pom.xml install -DskipTests'])

if __name__ == '__main__':
    unittest.main()
