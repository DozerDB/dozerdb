#
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
"""Browser single sign-on rules kept in two tiers: the server (BrowserParameters.java) strips the parameters
Browser sets itself and refuses secrets and remote plain-http endpoints, and Browser (pkceFlow.ts) applies the
same rules again to whatever discovery hands it. The two copies must name the same keys and the same loopback
hosts."""
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
JAVA = ROOT / 'core/src/main/java/org/dozerdb/security/BrowserParameters.java'
TS = ROOT / 'browser/src/shared/services/sso/pkceFlow.ts'

NAMES = ('SECRETS', 'AUTHORIZATION_OWNED', 'EXTRA_AUTHORIZATION_OWNED', 'TOKEN_OWNED')


def java_sets(source):
    sets = {}
    for name in NAMES:
        match = re.search(rf'\b{name}\s*=(.*?);', source, re.S)
        assert match, f'{name} not found in {JAVA.name}'
        body = match.group(1)
        keys = set(re.findall(r'"([^"]+)"', body))
        for other in re.findall(r'\b(AUTHORIZATION_OWNED|TOKEN_OWNED|SECRETS)\b', body):
            keys |= sets[other]
        sets[name] = keys
    return sets


def ts_sets(source):
    sets = {}
    for name in NAMES:
        match = re.search(rf'\bconst {name}\s*=\s*\[(.*?)\]', source, re.S)
        assert match, f'{name} not found in {TS.name}'
        body = match.group(1)
        keys = set(re.findall(r"'([^']+)'", body))
        for other in re.findall(r'\.\.\.(\w+)', body):
            keys |= sets[other]
        sets[name] = keys
    return sets


def java_loopback(source):
    match = re.search(r'LOOPBACK\s*=\s*Pattern\.compile\(\s*"((?:[^"\\]|\\.)*)"', source)
    assert match, f'LOOPBACK not found in {JAVA.name}'
    return match.group(1).replace('\\\\', '\\')


def ts_loopback(source):
    match = re.search(r'const LOOPBACK\s*=\s*/\^\((.*)\)\$/i\s*$', source, re.M)
    assert match, f'LOOPBACK not found in {TS.name}'
    return match.group(1)


class BrowserSsoParameterListsTest(unittest.TestCase):
    def setUp(self):
        self.java = JAVA.read_text(encoding='utf-8')
        self.ts = TS.read_text(encoding='utf-8')

    def test_server_and_browser_name_the_same_parameters(self):
        self.assertEqual(java_sets(self.java), ts_sets(self.ts))

    def test_server_and_browser_accept_the_same_loopback_hosts(self):
        self.assertEqual(java_loopback(self.java), ts_loopback(self.ts))

    def test_the_lists_hold_the_documented_keys(self):
        sets = ts_sets(self.ts)
        self.assertEqual(sets['SECRETS'], {'client_secret', 'client_assertion', 'client_assertion_type'})
        self.assertEqual(sets['TOKEN_OWNED'],
                         {'grant_type', 'code', 'code_verifier', 'redirect_uri', 'client_id', 'refresh_token'})
        self.assertEqual(sets['EXTRA_AUTHORIZATION_OWNED'] - sets['AUTHORIZATION_OWNED'], {'client_id', 'response_type'})


if __name__ == '__main__':
    unittest.main()
