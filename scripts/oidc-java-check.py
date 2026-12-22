#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Independently acquire a Keycloak token and prove Java Bolt policy against an owned fixture."""
import argparse
import json
import os
from pathlib import Path
from oidc_fixture import Fixture, ROOT, command, write_json
import wait_limit

# The Java driver the Neo4j 5.26.35 parent manages for this line's tests; recheck it on every Neo4j upgrade.
JAVA_DRIVER = '5.28.15'


def build_classpath(classpath):
    """Write the core module's test classpath to classpath through Maven, within the wait limit and at least the
    300 s it had (the Maven script may first wait for the shared repository lock)."""
    command([ROOT / 'scripts/maven.sh', '-q', '-pl', 'core', 'dependency:build-classpath',
             '-DincludeScope=test', '-Dmdep.outputFile=' + str(classpath)], timeout=wait_limit.seconds(at_least=300))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--state', type=Path, required=True)
    args = parser.parse_args()
    fixture = Fixture(args.state)
    try:
        with fixture.attempt('independent-java-admission'):
            fixture.assert_owned()
            fixture.validate_import()
            hosts = args.state / 'java.hosts'
            hosts.write_text('127.0.0.1 ' + fixture.config['idpHost'] + ' ' + fixture.config['dbHost'] + '\n')
            hosts.chmod(0o600)
            classpath = ROOT / 'core/target/oidc-client-classpath.txt'
            build_classpath(classpath)
            data = classpath.read_text().strip()
            if f'/neo4j-java-driver/{JAVA_DRIVER}/' not in data:
                raise RuntimeError('Independent Java driver pin differs')
            java = Path(os.environ['JAVA_HOME']) / 'bin/java'
            result = command([java, '-Djdk.net.hosts.file=' + str(hosts), '--class-path', data,
                              ROOT / 'scripts/OidcBoltProbe.java', args.state], timeout=wait_limit.seconds(at_least=90))
            if 'RESULT PASS' not in result:
                raise RuntimeError('Independent Java probe did not report success')
            path = args.state / 'evidence.json'
            evidence = json.loads(path.read_text())
            evidence.update(scenario='independent Java Keycloak access-token admission',
                            results=[line[5:] for line in result.splitlines() if line.startswith('PASS ')],
                            versions={'independentJavaDriver': JAVA_DRIVER, 'independentJavaJdk': 'Temurin 21.0.13.1+2'})
            write_json(path, evidence)
            print(result, end='')
        return 0
    except Exception as failure:
        print('RESULT FAIL (independent Java admission; ' + type(failure).__name__ + ')')
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
