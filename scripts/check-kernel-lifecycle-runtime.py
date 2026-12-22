#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Observe lifecycle class origins under the actual packaged launcher and authenticated clients."""
import argparse
import hashlib
import json
from pathlib import Path
import re
from urllib.parse import unquote, urlparse
from zipfile import ZipFile

import smoke

MANIFEST = 'META-INF/dozerdb/kernel-lifecycle.sha256'
CLASS_LOAD = re.compile(r'\s(org\.neo4j\.kernel\.impl\.api\.(?:KernelTransactionImplementation|KernelTransactions)(?:\$[\w$]+)?) source: (\S+)')
VERIFIED = re.compile(r'DozerDB lifecycle hooks verified: origin=(\S+) loader=(\S+) classes=(\d+) manifestSHA256=([0-9a-f]{64})')


TRACE = re.compile(r'^lifecycle-classes-(\d+)\.log(?:\.(\d+))?$')


def configure(server):
    """Enable VM definition tracing before the registered smoke check starts its server. Unified logging rotates a
    file output by default (5 files of 20 MB), which can move the early class loads to an archived part or, after
    five rotations, overwrite them: filecount=0 turns rotation off for the trace (JDK 17 and 21 alike; the empty
    field before it keeps the default decorators)."""
    trace = server.work / 'lifecycle-classes-%p.log'
    with (server.home / 'conf/neo4j.conf').open('a') as config:
        config.write('\nserver.jvm.additional=-Xlog:class+load=debug:file=' + str(trace) + '::filecount=0\n')


def trace_lines(work):
    """Every line of the class-load traces in work, per JVM (lifecycle-classes-<pid>.log): its archived parts
    (.log.0, .log.1, ...) in the order the JVM wrote them, then its live file, so that a load line and its detail
    line stay adjacent across a part boundary."""
    parts = {}
    for path in work.iterdir():
        match = TRACE.match(path.name)
        if match:
            pid, number = match.groups()
            # The live file is the newest part: after every numbered one.
            parts.setdefault(int(pid), []).append((float('inf') if number is None else int(number), path))
    lines = []
    for pid in sorted(parts):
        for _, path in sorted(parts[pid]):
            lines += path.read_text(errors='replace').splitlines()
    return lines


def verify(server):
    """Verify the already running actual launcher and authenticated client effect."""
    server.query('CREATE (:LifecycleRuntimeProof {value: 104})')
    assert server.query('MATCH (n:LifecycleRuntimeProof) RETURN n.value')[0]['data'][0]['row'] == [104]
    name = ('dozerdb-plugin-' if server.mode == 'plugin' else 'dozerdb-core-') + smoke.VERSION + '.jar'
    owning = (server.home / 'lib' / name).resolve()
    with ZipFile(smoke.ROOT / 'core/target' / ('dozerdb-core-' + smoke.VERSION + '.jar')) as tested:
        frozen = tested.read(MANIFEST)
    expected = dict(line.split('  ', 1)[::-1] for line in frozen.decode().splitlines())
    verified = VERIFIED.findall((server.home / 'logs/debug.log').read_text())
    assert verified, 'Missing runtime CodeSource/hash verification record'
    runtime_origin, runtime_loader, count, manifest_hash = verified[-1]
    assert Path(unquote(urlparse(runtime_origin).path)).resolve() == owning, runtime_origin
    assert runtime_loader.endswith('ClassLoaders$AppClassLoader'), runtime_loader
    assert int(count) == len(expected)
    assert manifest_hash == hashlib.sha256(frozen).hexdigest()
    observed = {}
    lines = trace_lines(server.work)
    for index, line in enumerate(lines):
        match = CLASS_LOAD.search(line)
        if not match:
            continue
        classname, source = match.groups()
        entry = classname.replace('.', '/') + '.class'
        if entry not in expected:
            raise AssertionError('Unexpected loaded lifecycle companion: ' + classname)
        if source == '__JVM_LookupDefineClass__':
            # The VM marks explicit same-loader definitions this way; the runtime verifier reads their
            # actual ProtectionDomain CodeSource, and verifies every class from that owning artifact.
            origin = Path(unquote(urlparse(runtime_origin).path)).resolve()
        else:
            origin = Path(unquote(urlparse(source).path)).resolve()
            assert origin == owning, (classname, source, owning)
        detail = lines[index + 1] if index + 1 < len(lines) else ''
        assert 'ClassLoaders$AppClassLoader' in detail, (classname, detail)
        with ZipFile(origin) as actual:
            digest = hashlib.sha256(actual.read(entry)).hexdigest()
        assert digest == expected[entry], (classname, digest, expected[entry])
        observed[entry] = {'origin': str(origin), 'sha256': digest, 'loader': runtime_loader,
                           'vmDefinitionSource': source}
    assert set(observed) == set(expected), (sorted(set(expected) - set(observed)), server.work)
    report = {'mode': server.mode, 'manifestSha256': hashlib.sha256(frozen).hexdigest(), 'classes': observed}
    (server.work / 'lifecycle-runtime.json').write_text(json.dumps(report, indent=2) + '\n')
    print('PASS actual launcher lifecycle origins/hashes: ' + str(server.work / 'lifecycle-runtime.json'))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('mode', choices=['plugin', 'distribution'])
    args = parser.parse_args()
    server = smoke.Server(args.mode, None)
    try:
        configure(server)
        server.start()
        verify(server)
    except BaseException:
        if server.console:
            print(server.log())
        print('Runtime evidence: ' + str(server.work))
        raise
    finally:
        server.close()


if __name__ == '__main__':
    main()
