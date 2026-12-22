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
            for family in ('KernelTransactionImplementation', 'KernelTransactions'):
                for suffix in ('', '$A', '$B', '$C', '$D', '$E'):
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
