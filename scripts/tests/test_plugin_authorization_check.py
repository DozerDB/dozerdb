# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""How scripts/plugin-authorization-check.py reads the server's answers: the rows of the transactional endpoint,
its error, and the procedure settings, which Cypher 5 returns as one [name, value] pair per row."""
import importlib.util
import io
import json
import pathlib
import sys
import types
import unittest
from unittest import mock

SCRIPTS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))  # the script imports the smoke helper beside it
spec = importlib.util.spec_from_file_location('plugin_authorization_check', SCRIPTS / 'plugin-authorization-check.py')
check = importlib.util.module_from_spec(spec)
spec.loader.exec_module(check)


def answering(document):
    """Plugins against a server whose transactional endpoint answers every request with document; the requests it
    received are in the returned list."""
    requests = []

    def urlopen(request, timeout):
        requests.append(request)
        return io.BytesIO(json.dumps(document).encode())
    return check.Plugins(types.SimpleNamespace(url='http://localhost:7474')), urlopen, requests


def rows(*values):
    return {'results': [{'data': [{'row': [value]} for value in values]}], 'errors': []}


class ProcedureSettingsTests(unittest.TestCase):
    def test_each_row_is_one_name_and_value_pair(self):
        plugins, urlopen, _ = answering(rows(['dbms.security.procedures.unrestricted', 'apoc.*, gds.*'],
                                             ['dbms.security.procedures.allowlist', '*']))
        with mock.patch.object(check.urllib.request, 'urlopen', urlopen):
            settings = check.procedure_settings(plugins)
        self.assertEqual(settings, {'dbms.security.procedures.unrestricted': 'apoc.*, gds.*',
                                    'dbms.security.procedures.allowlist': '*'})
        self.assertEqual(check.unrestricted(settings), {'apoc.*', 'gds.*'})

    def test_a_setting_the_server_does_not_list_is_absent_and_not_guessed(self):
        plugins, urlopen, _ = answering(rows(['dbms.security.procedures.allowlist', '*']))
        with mock.patch.object(check.urllib.request, 'urlopen', urlopen):
            settings = check.procedure_settings(plugins)
        with self.assertRaises(KeyError):
            check.unrestricted(settings)


class AnswerTests(unittest.TestCase):
    def test_rows_are_the_first_column_and_the_request_carries_the_users_credentials(self):
        plugins, urlopen, requests = answering(rows(1, 2))
        with mock.patch.object(check.urllib.request, 'urlopen', urlopen):
            self.assertEqual(plugins.rows('RETURN 1', user='limited'), [1, 2])
        self.assertEqual(requests[0].full_url, 'http://localhost:7474/db/neo4j/tx/commit')
        self.assertTrue(requests[0].get_header('Authorization').startswith('Basic '))

    def test_a_server_error_is_never_read_as_rows(self):
        refusal = {'results': [], 'errors': [{'code': 'Neo.ClientError.Security.Forbidden', 'message': 'no'}]}
        plugins, urlopen, _ = answering(refusal)
        with mock.patch.object(check.urllib.request, 'urlopen', urlopen):
            with self.assertRaisesRegex(AssertionError, 'Neo.ClientError.Security.Forbidden'):
                plugins.rows('RETURN 1')
            self.assertEqual(plugins.forbidden('CREATE ()'), 'no')

    def test_a_statement_that_ran_is_not_a_refusal(self):
        plugins, urlopen, _ = answering(rows(1))
        with mock.patch.object(check.urllib.request, 'urlopen', urlopen):
            with self.assertRaises(AssertionError):
                plugins.forbidden('CREATE ()')


if __name__ == '__main__':
    unittest.main()
