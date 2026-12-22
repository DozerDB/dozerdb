#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Public CLI acceptance for delayed Docker probes and terminal attempt evidence."""
import argparse
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
WRAPPER = '''#!{python}
import os, sys
args = sys.argv[1:]
fault = os.environ.get('OIDC_PROBE_FAULT')
if fault == 'ownership-list' and args[0] == 'ps': sys.exit(87)
if fault == 'uncancellable' and args[:3] == ['container', 'rm', '--force']: sys.exit(87)
if fault in ('delayed', 'uncancellable') and '/runner/probe.mjs' in args:
    index = args.index('node')
    args[index:] = ['node', '-e', "const fs = require('fs'); const timer = setInterval(() => {{ if (fs.existsSync('/state/release-probe')) {{ clearInterval(timer); import('/runner/probe.mjs'); }} }}, 50)", *args[index + 1:]]
os.execv(os.environ['OIDC_REAL_DOCKER'], [os.environ['OIDC_REAL_DOCKER'], *args])
'''


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--image', default='dozerdb:calendar-local')
    args = parser.parse_args()
    parent = Path(tempfile.mkdtemp(prefix='dozerdb-oidc-probe-failures-'))
    state = parent / 'fixture'
    docker = shutil.which('docker')
    wrapper = parent / 'docker'
    wrapper.write_text(WRAPPER.format(python=sys.executable))
    wrapper.chmod(0o700)
    env = dict(os.environ, OIDC_REAL_DOCKER=docker, PATH=str(parent) + os.pathsep + os.environ['PATH'])

    def command(action):
        return [sys.executable, ROOT / 'scripts/oidc-fixture.py', action, '--state', state, '--image', args.image]

    def cli(action):
        result = subprocess.run(command(action), env=env, capture_output=True, text=True, timeout=1100)
        assert result.returncode == 0, f'{action}: {result.stdout}'
        return result

    def evidence():
        return json.loads((state / 'evidence.json').read_text())

    def probes():
        result = subprocess.run([docker, 'ps', '-q', '--filter', 'label=com.docker.compose.project=' + cfg['project'],
                                 '--filter', 'label=com.docker.compose.service=fixture-runner'],
                                capture_output=True, text=True, check=True)
        return result.stdout.split()

    try:
        cli('setup')
        cfg = json.loads((state / 'private.json').read_text())
        for mode in ('interrupt', 'timeout', 'uncancellable', 'interrupted-uncancellable'):
            (state / 'release-probe').unlink(missing_ok=True)
            previous = evidence()
            interrupt = mode.startswith('interrupt')
            uncancellable = mode.endswith('uncancellable')
            arguments = command('check') + ([] if interrupt else ['--probe-timeout', '2'])
            process = subprocess.Popen(arguments, env=dict(env, OIDC_PROBE_FAULT=(
                                       'uncancellable' if uncancellable else 'delayed')),
                                       stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
            try:
                deadline = time.monotonic() + 30
                while not probes():
                    assert process.poll() is None, 'check exited before delayed daemon probe'
                    assert time.monotonic() < deadline, 'probe never started'
                    time.sleep(0.1)
                launched = probes()
                if interrupt:
                    process.send_signal(signal.SIGINT)
                stdout, stderr = process.communicate(timeout=30)
                assert process.returncode != 0
                failed = evidence()
                expected = 'INTERRUPTED' if interrupt else 'FAIL'
                assert failed['status'] == expected
                assert failed['attemptId'] != previous['attemptId']
                if uncancellable:
                    assert probes(), 'fault did not leave a daemon probe alive'
                else:
                    assert not probes(), 'failed invocation left its daemon probe alive'
                    for identity in launched:
                        removed = subprocess.run([docker, 'container', 'inspect', identity], capture_output=True)
                        assert removed.returncode != 0, 'cancelled probe container was not removed'
                cli('check')
                second = evidence()
                assert second['status'] == 'PASS'
                assert any(item['attemptId'] == failed['attemptId'] and item['status'] == expected
                           for item in second['attempts'])
                (state / 'release-probe').touch()
                deadline = time.monotonic() + 30
                while probes():
                    assert time.monotonic() < deadline, 'delayed daemon probe never exited'
                    time.sleep(0.1)
                if uncancellable:
                    late = json.loads((state / 'probes' / (failed['attemptId'] + '.json')).read_text())
                    assert late['status'] == 'PASS', 'late real probe did not finish'
                    for identity in launched:
                        finished = subprocess.run([docker, 'container', 'inspect', identity], capture_output=True, text=True, check=True)
                        assert json.loads(finished.stdout)[0]['State']['ExitCode'] == 0
                assert evidence() == second, 'late daemon probe overwrote terminal result or subsequent attempt history'
                for section in ('native', 'secrets', 'userPasswords'):
                    assert all(secret not in json.dumps(second) + stdout + stderr for secret in cfg[section].values())
                print(f'PASS {mode}: terminal failure and next attempt survive delayed daemon output', flush=True)
            finally:
                if process.poll() is None:
                    process.kill()
                    process.communicate()
        prior = evidence()
        failed = subprocess.run(command('check'), env=dict(env, OIDC_PROBE_FAULT='ownership-list'),
                                capture_output=True, text=True, timeout=30)
        assert failed.returncode != 0
        latest = evidence()
        assert latest['status'] == 'FAIL' and latest['attemptId'] != prior['attemptId']
        cli('teardown')
        exported = json.loads((parent / 'fixture-evidence.json').read_text())
        assert exported['status'] == 'FAIL' and exported['attemptId'] == latest['attemptId']
        print('PASS ownership inspection failure survives recovered teardown', flush=True)
        for section in ('native', 'secrets', 'userPasswords'):
            assert all(secret not in json.dumps(exported) for secret in cfg[section].values())
        print('RESULT PASS', flush=True)
        return 0
    finally:
        if (state / 'private.json').exists():
            cli('teardown')
        if not state.exists():
            shutil.rmtree(parent)


if __name__ == '__main__':
    try:
        sys.exit(main())
    except Exception as exc:
        print(f'RESULT FAIL ({type(exc).__name__}: {exc})', flush=True)
        sys.exit(1)
