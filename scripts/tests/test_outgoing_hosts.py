# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The host inventory of the outgoing-traffic check, and the reviewed list it is compared with."""
import io
from pathlib import Path
import sys
import unittest
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts'))
import outgoing_hosts


def jar(**entries):
    packed = io.BytesIO()
    with zipfile.ZipFile(packed, 'w') as archive:
        for name, content in entries.items():
            archive.writestr(name.replace('__', '/').replace('_dot_', '.'), content)
    return packed.getvalue()


class ScanTests(unittest.TestCase):
    def test_hosts_of_urls_sockets_and_urls_with_credentials_are_found(self):
        self.assertEqual(outgoing_hosts.named(b'"https://a.example/x" wss://b.example "https://key@c.example/1"'),
                         {'a.example', 'b.example', 'c.example'})

    def test_a_neo4j_host_is_found_without_a_scheme_and_a_package_is_not(self):
        self.assertEqual(outgoing_hosts.named(b'"new.neo4j.io" org.neo4j.io.fs com.neo4j.com x@neo4j.com'),
                         {'new.neo4j.io'})

    def test_the_own_machine_is_no_outside_host(self):
        self.assertEqual(outgoing_hosts.named(b'http://localhost:7474 http://127.0.0.1'), set())

    def test_a_jar_gives_its_component_with_its_hosts_and_its_http_clients(self):
        data = jar(a__B_dot_class=b'java/net/http/HttpClient https://udc.example/server',
                   META_dot_txt=b'', LICENSE_dot_txt=b'https://license.example')
        self.assertEqual(outgoing_hosts.scan('lib/neo4j-dbms-2026.11.0.jar', data),
                         {('neo4j-dbms', 'udc.example'), ('neo4j-dbms', outgoing_hosts.CONNECTS)})

    def test_the_classes_a_newer_java_runs_are_read_and_licences_are_not(self):
        data = jar(**{'META-INF__versions__21__A_dot_class': b'https://hidden.example',
                      'META-INF__LICENSE': b'https://license.example', 'x__NOTICE_dot_txt': b'https://notice.example'})
        self.assertEqual(outgoing_hosts.scan('cypher-shell-1.0.jar', data), {('cypher-shell', 'hidden.example')})

    def test_other_ways_to_connect_are_found_and_an_exception_class_is_not(self):
        for content in (b'openStream', b'java/net/Socket;', b'org/neo4j/driver/GraphDatabase', b'java/net/DatagramSocket'):
            self.assertEqual(outgoing_hosts.scan('a-1.0.jar', jar(A_dot_class=content)), {('a', outgoing_hosts.CONNECTS)})
        self.assertEqual(outgoing_hosts.scan('a-1.0.jar', jar(A_dot_class=b'java/net/SocketException')), set())

    def test_a_web_file_may_leave_the_scheme_out(self):
        data = jar(a_dot_js=b's.src="//cdn.example/a.js"', A_dot_class=b'"//comment.example/"')
        self.assertEqual(outgoing_hosts.scan('browser-1.0.jar', data), {('browser', 'cdn.example')})

    def test_any_change_to_a_watched_component_is_a_new_finding(self):
        one, two = (outgoing_hosts.scan('neo4j-udc-1.0.jar', jar(A_dot_class=content)) for content in (b'1', b'2'))
        self.assertEqual((len(one), len(two), len(one & two)), (1, 1, 0))

    def test_a_file_outside_a_jar_is_named_by_itself(self):
        self.assertEqual(outgoing_hosts.scan('startup/run.sh', b'wget https://get.example/x'),
                         {('file:run.sh', 'get.example')})

    def test_a_jar_inside_a_jar_is_a_component_of_its_own(self):
        inner = jar(x_dot_js=b'https://inner.example')
        self.assertEqual(outgoing_hosts.scan('outer-1.0.jar', jar(lib__inner_dot_jar=inner)),
                         {('inner', 'inner.example')})


class CompareTests(unittest.TestCase):
    def test_a_new_host_and_a_stale_review_are_both_reported(self):
        found = {('a', 'known.example'), ('a', 'new.example'), ('b', 'www.w3.org')}
        reviewed = outgoing_hosts.parse('# why\na known.example a link\n* www.w3.org a namespace\na gone.example a link\n')
        self.assertEqual(outgoing_hosts.compare(found, reviewed),
                         ([('a', 'new.example')], [('a', 'gone.example')]))

    def test_a_host_reviewed_for_one_component_is_new_in_another(self):
        reviewed = outgoing_hosts.parse('neo4j-udc udc.neo4j.com the usage report')
        new, _ = outgoing_hosts.compare({('neo4j-udc', 'udc.neo4j.com'), ('neo4j-other', 'udc.neo4j.com')}, reviewed)
        self.assertEqual(new, [('neo4j-other', 'udc.neo4j.com')])

    def test_a_line_without_a_reason_or_marked_unreviewed_is_refused(self):
        for line in ('a b.example', 'a b.example UNREVIEWED'):
            with self.assertRaisesRegex(ValueError, 'gives no reason'):
                outgoing_hosts.parse(line)

    def test_the_reviewed_list_parses_and_gives_no_neo4j_host_to_every_component(self):
        reviewed = outgoing_hosts.parse((ROOT / 'scripts/outgoing-hosts.txt').read_text())
        self.assertIn(('neo4j-udc', 'udc.neo4j.com'), reviewed)
        for part, host in reviewed:
            if part == '*':
                self.assertFalse('neo4j' in host or host == outgoing_hosts.CONNECTS, host)


if __name__ == '__main__':
    unittest.main()
