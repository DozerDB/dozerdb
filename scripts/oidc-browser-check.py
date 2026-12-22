#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Sign in to the packaged Browser of an owned fixture through Keycloak PKCE and prove its policy headlessly.

Runs scripts/stack/oidc-runner/browser-sso.mjs in the fixture's pinned runner image against the fixture's
database and Keycloak. Only scenario names, versions and the result are printed or kept as evidence.
"""
import argparse
import json
from pathlib import Path
from oidc_fixture import Fixture, command, write_json


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--state', type=Path, required=True)
    args = parser.parse_args()
    fixture = Fixture(args.state)
    try:
        with fixture.attempt('packaged-browser-sso'):
            fixture.assert_owned()
            fixture.validate_import()
            fixture.host_probe()
            # Node (Playwright's request client) trusts the run CA explicitly; Chromium uses its own NSS store.
            # Not a wait limit: the bound of the whole container-side lane, six times its longest passing run
            # (290 s); its own waits take the wait limit inside the runner.
            result = fixture.compose('run', '--rm', '--no-deps', '-e', 'NODE_EXTRA_CA_CERTS=/state/tls/root.crt',
                                     'fixture-runner', 'node', '/runner/browser-sso.mjs', timeout=1800)
            if 'RESULT PASS' not in result:
                raise RuntimeError('Packaged Browser SSO lane did not report success')
            path = args.state / 'evidence.json'
            evidence = json.loads(path.read_text())
            evidence.update(scenario='packaged Browser Authorization Code with S256 PKCE sign-in and session lifecycle',
                            results=[line[5:] for line in result.splitlines() if line.startswith('PASS ')],
                            versions={'chromium': next((line.split()[-1] for line in result.splitlines()
                                                        if line.startswith('VERSION chromium ')), 'unknown'),
                                      'packagedBrowserJavascriptDriver': '5.26.0'})
            write_json(path, evidence)
            print(result, end='')
        return 0
    except Exception as failure:
        # command() keeps only the runner's PASS and RESULT FAIL lines (scenario, line, error class) in its error.
        detail = str(failure) if isinstance(failure, RuntimeError) else ''
        print('RESULT FAIL (packaged Browser SSO; ' + type(failure).__name__ + ')' + (' ' + detail if detail else ''))
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
