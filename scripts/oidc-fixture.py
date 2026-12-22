#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""The existing gate stack's isolated OIDC fixture: setup/check/validate/reset/teardown.

State must name a new directory under an existing parent. Credentials stay there
(mode 0700) until teardown; only allowlisted evidence survives. Reset destroys
only this owned project and produces fresh keys, passwords, names and ports.

setup starts Keycloak and a TLS DozerDB with the seeded identities and returns once
real tokens are issued and native and token policy is observed; validate runs every
OIDC lane of the release gate (the fixture rows of scripts/release_checks.py) against
it in the gate's order, judged as the gate judges them, and prints one LANE line per
lane and RESULT PASS only when all passed. Lanes print only sanitized lines.
"""
import argparse
import os
from pathlib import Path
import subprocess
import sys
from oidc_fixture import Fixture, ROOT
import release_checks
from release_line import default_image


def validate(state):
    """Run each fixture lane of the gate against the fixture in state; return the names of the failed ones."""
    failures = []
    factor = release_checks.time_factor(os.environ)
    for check in release_checks.CHECKS:
        if not check.fixture:
            continue
        limit = release_checks.limit(check, factor)
        print(f'RUN  {check.name}', flush=True)
        command = [str(part) for part in check.command(release_checks.Context(fixture_state=str(state)))]
        try:
            # Standard error is not shown: it can carry raw provider output. Each lane reports its scenarios on
            # standard output and keeps its evidence in the state's evidence.json.
            result = subprocess.run(command, cwd=ROOT, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
                                    timeout=limit)
            print(result.stdout, end='', flush=True)
            judged = release_checks.outcome(result.stdout, result.returncode, check.result_line, check.security)
        except subprocess.TimeoutExpired:
            judged = release_checks.Outcome('FAIL', f'stopped after its time limit of {limit} s')
        print(f'LANE {judged.status} {check.name}' + (f': {judged.detail}' if judged.detail else ''), flush=True)
        if judged.status != 'PASS':
            failures.append(check.name)
    return failures


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('setup', 'check', 'validate', 'reset', 'teardown'))
    parser.add_argument('--state', type=Path, required=True)
    parser.add_argument('--image', help='local image; setup uses the line manifest, reset retains its original image')
    parser.add_argument('--probe-timeout', type=float, default=900, help='probe deadline in seconds (default: 900)')
    args = parser.parse_args()
    if not 0 < args.probe_timeout <= 900:
        parser.error('--probe-timeout must be greater than zero and at most 900 seconds')
    fixture = None
    try:
        if args.action in ('reset', 'teardown'):
            fixture = Fixture(args.state, allow_changed=True)
            fixture.close(whole_project=True)
        if args.action in ('setup', 'reset'):
            image = args.image or (fixture.config['image'] if fixture else default_image(None))
            fixture = Fixture.create(args.state, image)
            print(fixture.start(probe_timeout=args.probe_timeout), end='')
            print(f'Private fixture state: {args.state}; host resolver/CA configuration: host.curl')
        elif args.action == 'check':
            print(Fixture(args.state).check(probe_timeout=args.probe_timeout), end='')
        elif args.action == 'validate':
            Fixture(args.state).assert_owned()
            failures = validate(args.state)
            print('RESULT ' + (f'FAIL ({", ".join(failures)})' if failures else 'PASS'))
            return 1 if failures else 0
        else:
            print('RESULT PASS (owned fixture removed)')
        return 0
    except Exception as exc:
        print(f'RESULT FAIL ({type(exc).__name__}: {exc})')
        # A failed setup still has an ownership-checked teardown path; never delete unknown state.
        return 1


if __name__ == '__main__':
    sys.exit(main())
