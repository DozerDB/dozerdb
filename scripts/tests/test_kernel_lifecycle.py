# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Public manifest command preserves unchanged build inputs across reactor invocations."""
import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / 'kernel-lifecycle.py'
PACKAGE = 'org/neo4j/kernel/impl/api/'
MANIFEST = 'META-INF/dozerdb/kernel-lifecycle.sha256'


class ManifestCommandTests(unittest.TestCase):
    def test_repeated_manifest_keeps_unchanged_mtime_but_updates_changed_class_bytes(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            classes = []
            for family, companions in (('KernelTransactionImplementation', 'ABCDEF'), ('KernelTransactions', 'ABC')):
                for suffix in ('', *('$' + companion for companion in companions)):
                    path = root / PACKAGE / (family + suffix + '.class')
                    path.parent.mkdir(parents=True, exist_ok=True)
                    path.write_bytes(path.name.encode())
                    classes.append(path)
            def run():
                subprocess.run([sys.executable, str(SCRIPT), '--manifest', str(root)], check=True)
            run()
            manifest = root / MANIFEST
            frozen = manifest.read_bytes()
            os.utime(manifest, ns=(1_000_000_000, 1_000_000_000))
            run()
            self.assertEqual(manifest.stat().st_mtime_ns, 1_000_000_000,
                             'Unchanged manifest must not trigger a new component JAR')
            self.assertEqual(manifest.read_bytes(), frozen)
            classes[0].write_bytes(b'changed compiled class')
            run()
            self.assertNotEqual(manifest.read_bytes(), frozen)
            self.assertIn(hashlib.sha256(b'changed compiled class').hexdigest().encode(), manifest.read_bytes())


class GeneratorRefusalTests(unittest.TestCase):
    def test_a_source_with_an_unrecorded_hash_is_refused_and_nothing_is_generated(self):
        import zipfile
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            archive = root / 'kernel-sources.jar'
            with zipfile.ZipFile(archive, 'w') as sources:
                for family in ('KernelTransactionImplementation', 'KernelTransactions'):
                    sources.writestr(PACKAGE + family + '.java', '/*\n * header\n */\nclass ' + family + ' {}\n')
            output = root / 'generated'
            result = subprocess.run([sys.executable, str(SCRIPT), str(archive), str(output)],
                                    capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('Unrecognized Neo4j source for lifecycle overlay', result.stderr)
            self.assertFalse(output.exists(), 'An unrecognized source must not produce an overlay')

    def test_an_absent_or_repeated_anchor_is_refused(self):
        import runpy
        replace_once = runpy.run_path(str(SCRIPT), run_name='kernel_lifecycle')['replace_once']
        self.assertEqual(replace_once('a b c', 'b', 'x'), 'a x c')
        for source in ('a c', 'a b b c'):
            with self.assertRaisesRegex(ValueError, 'anchor is absent or ambiguous'):
                replace_once(source, 'b', 'x')
