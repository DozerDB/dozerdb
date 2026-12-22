#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Public fixture CLI failure acceptance with real owned Docker resources.

A Docker executable wrapper injects build failure and a stalled preparation
process. All allocation and cleanup still use the normal fixture CLI. The
120-second preparation timeout is exercised without shortening its deadline.
"""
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
import os, subprocess, sys
args = sys.argv[1:]
fault = os.environ.get('OIDC_DOCKER_FAULT')
docker = os.environ['OIDC_REAL_DOCKER']
if args[0] == 'build' and fault == 'build': sys.exit(87)
if args[0] == 'build' and fault == 'after-build':
    result = subprocess.call([docker, *args])
    sys.exit(result or 87)
if args[0] == 'create' and fault == 'stalled-prepare':
    args[-2:] = ['node', '-e', 'setInterval(() => {{}}, 1000)']
os.execv(docker, [docker, *args])
'''


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--image', default='dozerdb:calendar-local')
    args = parser.parse_args()
    parent = Path(tempfile.mkdtemp(prefix='dozerdb-oidc-failures-'))
    docker = shutil.which('docker')
    wrapper = parent / 'docker'
    wrapper.write_text(WRAPPER.format(python=sys.executable))
    wrapper.chmod(0o700)
    env = dict(os.environ, OIDC_REAL_DOCKER=docker,
               PATH=str(parent) + os.pathsep + os.environ['PATH'])
    states = []

    def command(action, state):
        return [sys.executable, ROOT / 'scripts/oidc-fixture.py', action,
                '--state', state, '--image', args.image]

    def cli(action, state, fault='', success=True):
        result = subprocess.run(command(action, state), env=dict(env, OIDC_DOCKER_FAULT=fault),
                                capture_output=True, text=True, timeout=1100)
        assert (result.returncode == 0) == success, f'{action} unexpected result: {result.stdout}'
        return result

    def remove(state):
        cfg = json.loads((state / 'private.json').read_text())
        cli('teardown', state)
        assert not state.exists(), 'owned state survived teardown'
        for kind, options in [('container', ['ps', '-aq']), ('volume', ['volume', 'ls', '-q']),
                              ('network', ['network', 'ls', '-q'])]:
            result = subprocess.run([docker, *options, '--filter', 'label=com.docker.compose.project=' + cfg['project']],
                                    capture_output=True, text=True, check=True)
            assert not result.stdout.strip(), f'owned {kind} survived teardown'
        result = subprocess.run([docker, 'image', 'ls', '-q', '--filter', 'reference=' + cfg['runnerTag']],
                                capture_output=True, text=True, check=True)
        assert not result.stdout.strip(), 'owned runner tag survived teardown'
        evidence = json.loads((parent / (state.name + '-evidence.json')).read_text())
        assert evidence['status'] in ('FAIL', 'INTERRUPTED')
        assert evidence['attemptId'] and evidence['finishedAt']
        for section in ('native', 'secrets', 'userPasswords'):
            assert all(secret not in json.dumps(evidence) for secret in cfg[section].values())

    try:
        for fault in ('build', 'after-build'):
            state = parent / fault
            states.append(state)
            cli('setup', state, fault, success=False)
            remove(state)
            print(f'PASS {fault} owned partial setup recovered without private state or image', flush=True)
        for mode in ('interrupt', 'timeout'):
            state = parent / mode
            states.append(state)
            process = subprocess.Popen(command('setup', state), env=dict(env, OIDC_DOCKER_FAULT='stalled-prepare'),
                                       stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
            try:
                deadline = time.monotonic() + 60
                while True:
                    assert process.poll() is None, 'setup exited before stalled preparation'
                    assert time.monotonic() < deadline, 'preparation never started'
                    if (state / 'private.json').exists():
                        cfg = json.loads((state / 'private.json').read_text())
                        helper = cfg['project'] + '-prepare'
                        inspect = subprocess.run([docker, 'container', 'inspect', helper], capture_output=True, text=True)
                        if inspect.returncode == 0 and json.loads(inspect.stdout)[0]['State']['Running']:
                            break
                    time.sleep(0.1)
                if mode == 'interrupt':
                    process.send_signal(signal.SIGINT)
                stdout, stderr = process.communicate(timeout=150)
                assert process.returncode != 0
                if mode == 'timeout':
                    assert 'TimeoutExpired' in stdout
                inspect = subprocess.run([docker, 'container', 'inspect', helper], capture_output=True, text=True, check=True)
                assert json.loads(inspect.stdout)[0]['State']['Running'], 'failure did not leave a live helper to recover'
                remove(state)
                print(f'PASS {mode} stopped live owned preparation before erasing mounted secrets', flush=True)
            finally:
                if process.poll() is None:
                    process.kill()
                    process.communicate()
        print('RESULT PASS', flush=True)
        return 0
    finally:
        for state in states:
            if (state / 'private.json').exists():
                cli('teardown', state)
        # Only erase this acceptance directory after every mounted private directory is gone.
        # If teardown refuses, retain it for ownership-safe recovery.
        assert not any(state.exists() for state in states)
        shutil.rmtree(parent)


if __name__ == '__main__':
    try:
        sys.exit(main())
    except Exception as exc:
        print(f'RESULT FAIL ({type(exc).__name__}: {exc})', flush=True)
        sys.exit(1)
