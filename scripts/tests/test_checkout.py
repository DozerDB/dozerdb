# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The checkout's own build directory of scripts/checkout.py."""
import pathlib
import sys
import tempfile
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
import checkout  # noqa: E402


class LocalDirectoryTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = pathlib.Path(directory.name).resolve()

    def test_the_directory_is_at_the_real_root_beside_the_shared_build_directory(self):
        self.assertEqual(checkout.LOCAL, SCRIPTS.parent.resolve() / '.build-local')
        self.assertNotIn('.build', checkout.LOCAL.relative_to(checkout.ROOT).parts)

    def test_a_path_is_returned_and_the_directory_created(self):
        base = self.root / '.build-local'
        self.assertEqual(checkout.local('docker-context', base), base / 'docker-context')
        self.assertTrue(base.is_dir())
        self.assertFalse((base / 'docker-context').exists())
        self.assertEqual(checkout.local('maven.lock', base), base / 'maven.lock')

    def test_a_symbolic_link_in_its_place_is_refused(self):
        shared = self.root / 'shared'
        shared.mkdir()
        base = self.root / '.build-local'
        base.symlink_to(shared)
        with self.assertRaises(SystemExit) as raised:
            checkout.local('maven.lock', base)
        self.assertIn('symbolic link', str(raised.exception))


if __name__ == '__main__':
    unittest.main()
