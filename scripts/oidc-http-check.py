#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Prove HTTP bearer admission on the packaged image of an owned OIDC fixture.

A host-side Python HTTP client (no driver, no Node runner) acquires Keycloak access tokens itself and calls the
transactional HTTP endpoint and the Query API over verified HTTPS. Scenarios: a valid token reads; the same limited
user is refused writes and administration with unchanged state; a token for another audience, a token issued
without the database scope and an expired token are refused. The missing-scope case adds a client scope and a
client through the realm's admin API for this run only and removes both afterwards. Waiting for the token to expire
takes about two minutes: the fixture issues tokens for 120 s, and the check waits at most that lifetime plus a few
seconds of clock skew. Tokens never appear in output.
"""
import argparse
import base64
import http.client
import json
import secrets
import socket
import ssl
import time
from pathlib import Path
from urllib.parse import urlencode, urlsplit

from oidc_fixture import Fixture, write_json
import wait_limit

REALM = '/realms/dozer-fixture'
# Access-token lifetime the fixture configures for its clients, in seconds.
TOKEN_LIFESPAN = 120


class PinnedHttps(http.client.HTTPSConnection):
    """Connects to loopback while keeping the canonical host name for SNI and certificate verification."""

    def connect(self):
        sock = socket.create_connection(('127.0.0.1', self.port), self.timeout)
        self.sock = self._context.wrap_socket(sock, server_hostname=self.host)


class Client:
    def __init__(self, config, ca):
        self.config = config
        self.context = ssl.create_default_context(cafile=str(ca))
        self.secrets = []

    def request(self, origin, method, path, body=None, headers=None, form=None):
        parts = urlsplit(origin)
        # The shared request limit (scripts/wait_limit.py), at least the 15 s it had.
        connection = PinnedHttps(parts.hostname, parts.port, context=self.context, timeout=wait_limit.request(15))
        headers = dict(headers or {})
        data = None
        if form is not None:
            data = urlencode(form)
            headers['Content-Type'] = 'application/x-www-form-urlencoded'
        elif body is not None:
            data = json.dumps(body)
            headers['Content-Type'] = 'application/json'
        headers.setdefault('Accept', 'application/json')
        try:
            connection.request(method, path, body=data, headers=headers)
            response = connection.getresponse()
            text = response.read(1048576).decode('utf-8', 'replace')
            # No response may echo a credential back to the client.
            for secret in self.secrets:
                assert secret not in text, 'credential material echoed in a response'
            return response.status, dict(response.getheaders()), text
        finally:
            connection.close()

    def token(self, client_id, client_secret, scope=None):
        form = {'grant_type': 'client_credentials', 'client_id': client_id, 'client_secret': client_secret}
        if scope:
            form['scope'] = scope
        status, _, text = self.request(self.config['idpOrigin'], 'POST', REALM + '/protocol/openid-connect/token',
                                       form=form)
        assert status == 200, f'token issuance returned {status}'
        token = json.loads(text)['access_token']
        self.secrets.append(token)
        return token

    def admin_api(self, token, method, path, body=None):
        return self.request(self.config['idpOrigin'], method, '/admin' + REALM + path, body=body,
                            headers={'Authorization': 'Bearer ' + token})

    def cypher(self, route, statement, database='neo4j', bearer=None, basic=None):
        """Return (HTTP status, first error code or None, first-column values)."""
        if bearer is not None:
            authorization = 'Bearer ' + bearer
        else:
            authorization = 'Basic ' + base64.b64encode(f'{basic[0]}:{basic[1]}'.encode()).decode()
        if route == 'transactional':
            path, body = f'/db/{database}/tx/commit', {'statements': [{'statement': statement}]}
        else:
            path, body = f'/db/{database}/query/v2', {'statement': statement}
        status, _, text = self.request(self.config['dbOrigin'], 'POST', path, body=body,
                                       headers={'Authorization': authorization})
        try:
            data = json.loads(text) if text else {}
        except ValueError:
            data = {}
        errors = data.get('errors') or []
        if errors:
            return status, errors[0].get('code'), None
        if route == 'transactional':
            rows = [row['row'][0] for row in data['results'][0]['data']] if data.get('results') else []
        else:
            rows = [row[0] for row in data.get('data', {}).get('values', [])]
        return status, None, rows


def claims(token):
    payload = token.split('.')[1]
    return json.loads(base64.urlsafe_b64decode(payload + '=' * (-len(payload) % 4)))


def audiences(token):
    audience = claims(token).get('aud') or []
    return audience if isinstance(audience, list) else [audience]


ROUTES = ('transactional', 'query-api')
READ = 'MATCH (n:FixtureProbe) RETURN n.value AS value'


def scenarios(client, config):
    admin = ('neo4j', config['native']['admin'])
    results = []

    def passed(name):
        results.append(name)
        print('PASS ' + name, flush=True)

    def admitted(token, label):
        for route in ROUTES:
            status, code, rows = client.cypher(route, READ, bearer=token)
            assert code is None and rows == [41], f'{label} {route}: {status} {code} {rows}'

    def refused(token, label):
        for route in ROUTES:
            status, code, _ = client.cypher(route, 'RETURN 1', bearer=token)
            assert status == 401 and code == 'Neo.ClientError.Security.Unauthorized', \
                f'{label} {route}: {status} {code}'

    # Positive control for every refusal below: the native administrator reaches both routes.
    for route in ROUTES:
        status, code, rows = client.cypher(route, READ, basic=admin)
        assert code is None and rows == [41], f'native control {route}: {status} {code} {rows}'
    passed('native-administrator-control')

    service = client.token('dozer-service', config['secrets']['service'])
    assert 'dozerdb' in audiences(service)
    admitted(service, 'valid service token')
    passed('valid-access-token-reads')

    for route in ROUTES:
        for database, statement in (('neo4j', 'MATCH (n:FixtureProbe) SET n.value = 999'),
                                    ('system', 'CREATE ROLE oidc_http_forbidden_role'),
                                    ('system', "CREATE USER oidc_http_forbidden SET PASSWORD 'test-only-canary-123'")):
            status, code, _ = client.cypher(route, statement, database=database, bearer=service)
            assert code == 'Neo.ClientError.Security.Forbidden', f'limited {route} {statement}: {status} {code}'
    _, code, rows = client.cypher('transactional', READ, basic=admin)
    assert code is None and rows == [41], rows
    _, code, rows = client.cypher('transactional', 'SHOW ROLES YIELD role WHERE role = "oidc_http_forbidden_role" '
                                  'RETURN role', database='system', basic=admin)
    assert code is None and rows == [], rows
    _, code, rows = client.cypher('transactional', 'SHOW USERS YIELD user WHERE user = "oidc_http_forbidden" '
                                  'RETURN user', database='system', basic=admin)
    assert code is None and rows == [], rows
    passed('limited-user-refused-write-and-administration')

    operator = client.token('fixture-operator', config['secrets']['operator'])
    assert 'dozerdb' not in audiences(operator)
    refused(operator, 'wrong audience')
    passed('wrong-audience-refused')

    run = secrets.token_hex(4)
    scope_name, client_name = 'dozerdb-database-' + run, 'dozer-scoped-' + run
    client_secret = secrets.token_urlsafe(32)
    client.secrets.append(client_secret)
    created = []
    try:
        status, headers, _ = client.admin_api(operator, 'POST', '/client-scopes', {
            'name': scope_name, 'protocol': 'openid-connect',
            'attributes': {'include.in.token.scope': 'true', 'display.on.consent.screen': 'false'},
            'protocolMappers': [{'name': 'database-resource', 'protocol': 'openid-connect',
                                 'protocolMapper': 'oidc-audience-mapper',
                                 'config': {'included.custom.audience': 'dozerdb', 'access.token.claim': 'true',
                                            'id.token.claim': 'false'}}]})
        assert status == 201, f'client scope creation returned {status}'
        scope_id = headers['Location'].rsplit('/', 1)[1]
        created.append('/client-scopes/' + scope_id)
        status, headers, _ = client.admin_api(operator, 'POST', '/clients', {
            'clientId': client_name, 'protocol': 'openid-connect', 'enabled': True, 'publicClient': False,
            'standardFlowEnabled': False, 'implicitFlowEnabled': False, 'directAccessGrantsEnabled': False,
            'serviceAccountsEnabled': True, 'fullScopeAllowed': False, 'secret': client_secret,
            'clientAuthenticatorType': 'client-secret',
            'attributes': {'access.token.signed.response.alg': 'RS256', 'access.token.header.type.rfc9068': 'true',
                           'access.token.lifespan': str(TOKEN_LIFESPAN)},
            'protocolMappers': [{'name': 'database-groups', 'protocol': 'openid-connect',
                                 'protocolMapper': 'oidc-group-membership-mapper',
                                 'config': {'claim.name': 'groups', 'full.path': 'true', 'access.token.claim': 'true',
                                            'id.token.claim': 'false', 'userinfo.token.claim': 'false'}}]})
        assert status == 201, f'client creation returned {status}'
        client_id = headers['Location'].rsplit('/', 1)[1]
        created.insert(0, '/clients/' + client_id)
        status, _, _ = client.admin_api(operator, 'PUT', f'/clients/{client_id}/optional-client-scopes/{scope_id}')
        assert status == 204, f'optional scope assignment returned {status}'
        status, _, text = client.admin_api(operator, 'GET', f'/clients/{client_id}/service-account-user')
        assert status == 200, status
        user_id = json.loads(text)['id']
        status, _, text = client.admin_api(operator, 'GET', '/groups?exact=true&search=db-service')
        group_id = next(group['id'] for group in json.loads(text) if group['name'] == 'db-service')
        status, _, _ = client.admin_api(operator, 'PUT', f'/users/{user_id}/groups/{group_id}')
        assert status == 204, f'group membership returned {status}'
        without = client.token(client_name, client_secret)
        assert 'dozerdb' not in audiences(without), 'audience present without its scope'
        assert scope_name not in claims(without).get('scope', '').split()
        refused(without, 'missing scope')
        scoped = client.token(client_name, client_secret, scope=scope_name)
        assert scope_name in claims(scoped).get('scope', '').split()
        admitted(scoped, 'scoped token')
        passed('missing-scope-refused')
    finally:
        for path in created:
            status, _, _ = client.admin_api(operator, 'DELETE', path)
            assert status == 204, f'cleanup of {path.split("/")[1]} returned {status}'

    expiring = client.token('dozer-service', config['secrets']['service'])
    admitted(expiring, 'token before expiry')
    # Not a wait limit: the time to the token's own expiry and two seconds more, waited out in full.
    wait = claims(expiring)['exp'] - time.time() + 2
    assert 0 < wait <= TOKEN_LIFESPAN + 10, wait
    time.sleep(wait)
    refused(expiring, 'expired token')
    passed('expired-token-refused')
    return results


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--state', type=Path, required=True)
    args = parser.parse_args()
    fixture = Fixture(args.state)
    try:
        with fixture.attempt('http-bearer-admission'):
            fixture.assert_owned()
            fixture.validate_import()
            client = Client(fixture.config, args.state / 'tls/root.crt')
            results = scenarios(client, fixture.config)
            path = args.state / 'evidence.json'
            evidence = json.loads(path.read_text())
            evidence.update(scenario='packaged HTTP bearer admission (Python http.client over verified HTTPS)',
                            results=results)
            write_json(path, evidence)
        print(f'RESULT PASS ({len(results)} scenarios)')
        return 0
    except Exception as failure:
        # The message can name a scenario and status code; it never includes a token or secret.
        print('RESULT FAIL (HTTP bearer admission; ' + type(failure).__name__ + ': ' + str(failure)[:300] + ')')
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
