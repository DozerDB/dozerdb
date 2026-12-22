#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Prove the OIDC token lifecycle of an owned fixture: revocation at Keycloak, expiry and driver renewal.

Runs scripts/stack/oidc-runner/lifecycle.mjs in the fixture's pinned runner image against the fixture's
database and Keycloak. It waits for real access tokens to expire (the fixture issues them for 120 seconds).
Only scenario names, status codes, measured seconds and versions are printed or kept as evidence. The lane
changes three dedicated Keycloak users and restores them before it ends.
"""
import argparse
import json
from pathlib import Path
from oidc_fixture import Fixture, write_json


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--state', type=Path, required=True)
    args = parser.parse_args()
    fixture = Fixture(args.state)
    try:
        with fixture.attempt('oidc-token-lifecycle'):
            fixture.assert_owned()
            fixture.validate_import()
            fixture.host_probe()
            # Not a wait limit: the bound of the whole container-side lane, nearly seven times its longest passing
            # run (132 s); its own waits take the wait limit inside the runner.
            result = fixture.compose('run', '--rm', '--no-deps', 'fixture-runner', 'node', '/runner/lifecycle.mjs',
                                     timeout=900)
            if 'RESULT PASS' not in result:
                raise RuntimeError('OIDC lifecycle lane did not report success')
            lines = result.splitlines()
            path = args.state / 'evidence.json'
            evidence = json.loads(path.read_text())
            evidence.update(scenario='OIDC token revocation, expiry, renewal and pooled reuse against Keycloak',
                            results=[line[5:] for line in lines if line.startswith('PASS ')],
                            measurements={line.split()[1]: float(line.split()[2])
                                          for line in lines if line.startswith('MEASURE ')},
                            observations=[line[9:] for line in lines if line.startswith('OBSERVED ')],
                            versions={'fixtureJavascriptDriver': next((line.split()[-1] for line in lines
                                                                       if line.startswith('VERSION javascript-driver ')),
                                                                      'unknown')})
            write_json(path, evidence)
            print(result, end='')
        return 0
    except Exception as failure:
        # The fixture's command() keeps only PASS and RESULT FAIL lines (scenario, line, error class).
        detail = str(failure) if isinstance(failure, RuntimeError) else ''
        print('RESULT FAIL (OIDC token lifecycle; ' + type(failure).__name__ + ')' + (' ' + detail if detail else ''))
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
