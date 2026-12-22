# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The published single sign-on demo (docker/keycloak-sso/docker-compose.yml) names this line's released image, and
its guide names the same users and ports. scripts/sso-quickstart-check.py runs the demo itself."""
import json
import pathlib
import re
import sys
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts'))
import release_line  # noqa: E402

COMPOSE = (ROOT / 'docker/keycloak-sso/docker-compose.yml').read_text()
REALM = json.loads((ROOT / 'docker/keycloak-sso/realm-config/dozerdb-realm.json').read_text())
GUIDE = next((ROOT / 'docs').rglob('sso-quickstart.md')).read_text()


class PublishedDemoTests(unittest.TestCase):
    def test_the_default_image_is_the_one_this_line_publishes(self):
        self.assertEqual(re.findall(r'\$\{DOZERDB_IMAGE:-([^}]+)\}', COMPOSE),
                         [release_line.required_manifest().image])

    def test_every_port_is_published_on_loopback_only(self):
        published = re.findall(r'^ +- "([^"]*:\d+)"$', COMPOSE, re.M)
        self.assertEqual(len(published), 3)
        for port in published:
            self.assertTrue(port.startswith('127.0.0.1:'), port)

    def test_the_guide_names_every_demo_user_with_its_role(self):
        users = {user['username']: user['groups'][0] for user in REALM['users']}
        mapping = re.search(r'group__to__role__mapping: (\S+)', COMPOSE).group(1)
        roles = dict(pair.split('=') for pair in mapping.split(';'))
        self.assertEqual(sorted(roles.values()), ['admin', 'architect', 'editor', 'publisher', 'reader'])
        self.assertEqual(sorted(roles), sorted('/' + group['name'] for group in REALM['groups']))
        self.assertEqual(sorted(users.values()), sorted(roles))
        for user, group in users.items():
            self.assertRegex(GUIDE, rf'\| `{user}` \| `{group}` \| `{roles[group]}` \|')

    def test_the_guide_names_every_variable(self):
        for variable in sorted(set(re.findall(r'\$\{([A-Z_]+):-', COMPOSE))):
            self.assertIn(f'`{variable}`', GUIDE)


if __name__ == '__main__':
    unittest.main()
