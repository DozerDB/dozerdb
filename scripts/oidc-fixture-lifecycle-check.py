#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Real public CLI acceptance: concurrent owned runs, repeatability and refusal.

Uses the existing gate Compose definition through oidc-fixture.py. No other
installation is stopped, renamed, pruned or adopted. No credentials are printed.
"""
import argparse
import json
from pathlib import Path
import subprocess
import shutil
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--image', default='dozerdb:calendar-local')
    args = parser.parse_args()
    parent = Path(tempfile.mkdtemp(prefix='dozerdb-oidc-acceptance-'))
    try:
        first, second = parent / 'first', parent / 'second'
        def cli(action, state, succeeds=True):
            print(f'RUN {action} {state.name} expected={"success" if succeeds else "refusal"}', flush=True)
            result = subprocess.run([sys.executable, ROOT / 'scripts/oidc-fixture.py', action,
                                     '--state', state, '--image', args.image], capture_output=True, text=True)
            if (result.returncode == 0) != succeeds:
                # The CLI emits only sanitized diagnostics; do not print its private state.
                raise AssertionError(f'{action}: unexpected status {result.returncode}: {result.stdout.strip()}')
            return result
        def config(path):
            return json.loads((path / 'private.json').read_text())
        try:
            cli('setup', first)
            a = config(first)
            cli('setup', second)
            b = config(second)
            assert a['project'] != b['project'] and a['idpOrigin'] != b['idpOrigin']
            assert {a[k] for k in ('idpPort', 'httpsPort', 'boltPort')}.isdisjoint(
                {b[k] for k in ('idpPort', 'httpsPort', 'boltPort')})
            assert a['secrets'] != b['secrets'] and a['native'] != b['native']
            assert (first / 'tls/root.crt').read_bytes() != (second / 'tls/root.crt').read_bytes()
            cli('check', first)
            cli('check', second)
            print('PASS two simultaneous fixtures retain distinct ports identities trust and policy', flush=True)
            prior_evidence = json.loads((first / 'evidence.json').read_text())
            original = (first / 'private.json').read_bytes()
            altered = json.loads(original)
            canary = 'fixture-failure-secret-CANARY-111'
            altered['secrets']['operator'] = canary
            (first / 'private.json').write_text(json.dumps(altered))
            try:
                failure = cli('check', first, succeeds=False)
                evidence_text = (first / 'evidence.json').read_text()
                failed_evidence = json.loads(evidence_text)
                assert failed_evidence.get('status') == 'FAIL', 'latest failed probe retained passing evidence'
                assert failed_evidence['attemptId'] != prior_evidence['attemptId']
                assert failed_evidence['scenario'] == 'realm clients identities and service group readback'
                assert canary not in evidence_text + failure.stdout + failure.stderr
            finally:
                (first / 'private.json').write_bytes(original)
            cli('check', first)
            restored_evidence = json.loads((first / 'evidence.json').read_text())
            assert restored_evidence['status'] == 'PASS'
            assert any(attempt['status'] == 'FAIL' for attempt in restored_evidence['attempts'])
            print('PASS failed check replaces stale pass and retains sanitized attempt history', flush=True)
            cli('setup', first, succeeds=False)
            unknown = parent / 'unknown'
            unknown.mkdir()
            (unknown / 'sentinel').write_text('another installation')
            cli('setup', unknown, succeeds=False)
            cli('teardown', unknown, succeeds=False)
            assert (unknown / 'sentinel').read_text() == 'another installation'
            print('PASS existing and unknown directories refused without mutation', flush=True)
            original = (first / 'private.json').read_bytes()
            altered = dict(a, owner='0' * 48)
            (first / 'private.json').write_text(json.dumps(altered))
            try:
                cli('teardown', first, succeeds=False)
                assert (first / 'private.json').exists()
            finally:
                (first / 'private.json').write_bytes(original)
            cli('check', first)
            print('PASS mismatched Docker owner refuses destructive teardown', flush=True)
            with (first / 'import/dozer-fixture-realm.json').open('a') as stream:
                stream.write('\n')
            cli('check', first, succeeds=False)
            cli('reset', first)
            reset = config(first)
            assert reset['project'] != a['project'] and reset['secrets'] != a['secrets']
            cli('check', first)
            cli('check', second)
            print('PASS changed import refuses reuse and owned reset restores deterministic policy', flush=True)
            cli('teardown', first)
            assert not first.exists()
            cli('check', second)
            last_pass = json.loads((second / 'evidence.json').read_text())
            altered = config(second)
            altered['secrets']['operator'] = canary
            (second / 'private.json').write_text(json.dumps(altered))
            failure = cli('check', second, succeeds=False)
            assert canary not in failure.stdout + failure.stderr
            cli('teardown', second)
            assert not second.exists()
            exported = json.loads((parent / 'second-evidence.json').read_text())
            assert exported['status'] == 'FAIL'
            assert exported['attemptId'] != last_pass['attemptId']
            assert exported['scenario'] == 'realm clients identities and service group readback'
            assert canary not in json.dumps(exported)
            print('PASS teardown exports the latest failure with its own attempt identity', flush=True)
            for name, secret_config in [('first', reset), ('second', b)]:
                evidence = (parent / (name + '-evidence.json')).read_text()
                for section in ('native', 'secrets', 'userPasswords'):
                    assert all(secret not in evidence for secret in secret_config[section].values())
                assert 'access_token' not in evidence and 'refresh_token' not in evidence
            print('PASS project-only teardown removes credentials and preserves sanitized evidence', flush=True)
            print('RESULT PASS', flush=True)
            return 0
        finally:
            for path in (first, second):
                if (path / 'private.json').exists():
                    result = cli('teardown', path)
                    assert not path.exists(), 'private fixture state survived teardown'
    finally:
        if not any((parent / name).exists() for name in ('first', 'second')):
            shutil.rmtree(parent)


if __name__ == '__main__':
    try:
        sys.exit(main())
    except Exception as exc:
        print(f'RESULT FAIL ({type(exc).__name__}: {exc})', flush=True)
        sys.exit(1)
