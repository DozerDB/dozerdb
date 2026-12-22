# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The class-load trace of scripts/check-kernel-lifecycle-runtime.py: rotation off, every part read in order."""
import importlib.util
from pathlib import Path
import sys
import tempfile
import types
import unittest

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
spec = importlib.util.spec_from_file_location('lifecycle_runtime', SCRIPTS / 'check-kernel-lifecycle-runtime.py')
lifecycle = importlib.util.module_from_spec(spec)
spec.loader.exec_module(lifecycle)

FIRST = 'org.neo4j.kernel.impl.api.KernelTransactionImplementation$CommandDecorator'
SECOND = 'org.neo4j.kernel.impl.api.KernelTransactions$Holder'
DETAIL = "[2.064s][debug][class,load]  klass: 0x1 super: 0x2 loader: [loader data: 0x3 of 'app' jdk.internal.loader.ClassLoaders$AppClassLoader]"


def load(name, at):
    return f'[{at}][info ][class,load] {name} source: __JVM_LookupDefineClass__'


class TraceOptionTests(unittest.TestCase):
    def test_configure_turns_rotation_off_for_the_trace(self):
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory) / 'home'
            (home / 'conf').mkdir(parents=True)
            (home / 'conf/neo4j.conf').write_text('server.default_listen_address=127.0.0.1\n')
            server = types.SimpleNamespace(work=Path(directory), home=home)
            lifecycle.configure(server)
            line = (home / 'conf/neo4j.conf').read_text().splitlines()[-1]
            self.assertEqual(line, 'server.jvm.additional=-Xlog:class+load=debug:file='
                             f'{Path(directory) / "lifecycle-classes-%p.log"}::filecount=0')


class TraceLinesTests(unittest.TestCase):
    """A trace that was rotated anyway (a JVM that ignores the option, an older run) is read whole: each JVM's
    archived parts in the order the JVM wrote them, then its live file, so a load line and its detail line stay
    adjacent across a part boundary."""

    def write(self, work, name, lines):
        (work / name).write_text(''.join(line + '\n' for line in lines))

    def test_every_rotated_part_is_read_before_the_live_file(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            self.write(work, 'lifecycle-classes-73931.log.1', [load(SECOND, '3.000s'), DETAIL])
            self.write(work, 'lifecycle-classes-73931.log.0', [load(FIRST, '2.064s'), DETAIL])
            self.write(work, 'lifecycle-classes-73931.log', ['[103.636s][info ][class,load] other source: jrt:/x'])
            lines = lifecycle.trace_lines(work)
        self.assertEqual(lines, [load(FIRST, '2.064s'), DETAIL, load(SECOND, '3.000s'), DETAIL,
                                 '[103.636s][info ][class,load] other source: jrt:/x'])

    def test_a_load_line_at_the_end_of_a_part_keeps_its_detail_from_the_next(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            self.write(work, 'lifecycle-classes-7.log.0', ['[0.1s][info][class,load] java.lang.Object source: x',
                                                           load(FIRST, '2.064s')])
            self.write(work, 'lifecycle-classes-7.log', [DETAIL])
            lines = lifecycle.trace_lines(work)
        self.assertEqual(lines[lines.index(load(FIRST, '2.064s')) + 1], DETAIL)

    def test_parts_are_ordered_by_number_not_by_name(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            for number in (10, 2, 0, 1):
                self.write(work, f'lifecycle-classes-5.log.{number}', [f'part {number}'])
            self.write(work, 'lifecycle-classes-5.log', ['live'])
            lines = lifecycle.trace_lines(work)
        self.assertEqual(lines, ['part 0', 'part 1', 'part 2', 'part 10', 'live'])

    def test_each_jvm_trace_is_read_whole_and_on_its_own(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            self.write(work, 'lifecycle-classes-11.log', ['eleven live'])
            self.write(work, 'lifecycle-classes-11.log.0', ['eleven part 0'])
            self.write(work, 'lifecycle-classes-9.log', ['nine live'])
            self.write(work, 'unrelated.log', ['not a trace'])
            lines = lifecycle.trace_lines(work)
        self.assertEqual(lines, ['nine live', 'eleven part 0', 'eleven live'])


if __name__ == '__main__':
    unittest.main()
