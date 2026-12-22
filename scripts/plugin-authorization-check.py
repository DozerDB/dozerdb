#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Check that the installed APOC and Open GDS plugins keep a limited native user's rights.

Usage: python3 scripts/plugin-authorization-check.py [--image dozerdb:lts-local]

Starts the image with NEO4J_PLUGINS='["apoc", "open-gds"]' (the entrypoint downloads the jars and lists both
namespaces as unrestricted), creates a user who may read only :Public nodes and a writer whose LOAD privilege is
denied, and calls plugin procedures as them over the HTTP API: writes, nested and inner-transaction Cypher,
background jobs, URL loading, file import, graph projection, algorithm write-back and the graph catalog. Every
expected refusal is paired with an administrator positive control, and state is verified as the administrator.
Exit status 0 and `RESULT PASS` mean every scenario held.
"""
import argparse
import base64
import json
import sys
import time
import urllib.request

import release_line
import smoke
import wait_limit

USERS = {'limited': 'limited-password-123', 'noload': 'noload-password-123'}


class Plugins:
    def __init__(self, server):
        self.server = server
        self.results = []

    def run(self, statement, user='neo4j', database='neo4j'):
        """Return (error code, error message, rows of first-column values)."""
        password = smoke.PASSWORD if user == 'neo4j' else USERS[user]
        request = urllib.request.Request(
            f'{self.server.url}/db/{database}/tx/commit',
            data=json.dumps({'statements': [{'statement': statement}]}).encode(),
            headers={'Content-Type': 'application/json', 'Accept': 'application/json',
                     'Authorization': 'Basic ' + base64.b64encode(f'{user}:{password}'.encode()).decode()})
        with urllib.request.urlopen(request, timeout=wait_limit.seconds(at_least=120)) as response:
            data = json.loads(response.read())
        if data['errors']:
            return data['errors'][0]['code'], data['errors'][0]['message'], None
        return None, None, [row['row'][0] for row in data['results'][0]['data']]

    def rows(self, statement, user='neo4j', database='neo4j'):
        code, message, rows = self.run(statement, user, database)
        assert code is None, f'{user}: {statement}: {code} {message}'
        return rows

    def forbidden(self, statement, user='limited'):
        code, message, _ = self.run(statement, user)
        assert code == 'Neo.ClientError.Security.Forbidden', f'{user}: {statement}: {code} {message}'
        return message

    def count(self, pattern='(n:Public)'):
        return self.rows(f'MATCH {pattern} RETURN count(*)')[0]

    def check(self, name, scenario):
        scenario()
        self.results.append(name)
        print('PASS ' + name, flush=True)


def procedure_settings(p):
    """The procedure settings the server lists, by name. Cypher 5 allows only RETURN after the YIELD of a SHOW
    command, so each row is one [name, value] pair."""
    return dict(p.rows(
        "SHOW SETTINGS YIELD name, value WHERE name IN ['dbms.security.procedures.unrestricted', "
        "'dbms.security.procedures.allowlist'] RETURN [name, value]"))


def unrestricted(settings):
    """The entries of dbms.security.procedures.unrestricted."""
    return {entry.strip() for entry in settings['dbms.security.procedures.unrestricted'].split(',')}


def scenarios(p):
    p.rows("CREATE (:Public {v: 1})-[:LINK]->(:Public {v: 2})-[:LINK]->(:Secret {v: 3})")
    for statement in ("CREATE USER limited SET PASSWORD 'limited-password-123' CHANGE NOT REQUIRED",
                      'CREATE ROLE limited_role',
                      'GRANT MATCH {*} ON GRAPH neo4j NODES Public TO limited_role',
                      'GRANT MATCH {*} ON GRAPH neo4j RELATIONSHIPS LINK TO limited_role',
                      'GRANT ROLE limited_role TO limited',
                      "CREATE USER noload SET PASSWORD 'noload-password-123' CHANGE NOT REQUIRED",
                      'CREATE ROLE no_load', 'DENY LOAD ON ALL DATA TO no_load',
                      'GRANT ROLES editor, no_load TO noload'):
        p.rows(statement, database='system')

    def inventory():
        settings = procedure_settings(p)
        assert {'apoc.*', 'gds.*'} <= unrestricted(settings), settings
        assert p.rows('RETURN apoc.version()')[0] and p.rows('RETURN gds.version()')[0]
        print('INFO unrestricted=' + settings['dbms.security.procedures.unrestricted']
              + ' allowlist=' + settings['dbms.security.procedures.allowlist'], flush=True)
    p.check('plugins-installed-unrestricted', inventory)

    def apoc_writes():
        p.forbidden("CALL apoc.create.node(['Public'], {v: 9}) YIELD node RETURN node")
        p.forbidden("CALL apoc.cypher.doIt('CREATE (:Public {v: 9})', {}) YIELD value RETURN value")
        p.forbidden("CALL apoc.merge.node(['Public'], {v: 9}) YIELD node RETURN node")
        assert p.count() == 2
        # Positive control: the administrator's identical call writes.
        p.rows("CALL apoc.create.node(['Probe'], {v: 9}) YIELD node RETURN count(node)")
        assert p.count('(n:Probe)') == 1
        p.rows('MATCH (n:Probe) DELETE n')
    p.check('apoc-writes-refused', apoc_writes)

    def apoc_nested_reads():
        assert p.rows("CALL apoc.cypher.run('MATCH (n) RETURN count(n) AS c', {}) YIELD value RETURN value.c",
                      'limited') == [2]
        assert p.rows('MATCH (n) RETURN count(n)', 'limited') == [2]
        assert p.rows("CALL apoc.cypher.run('MATCH (n) RETURN count(n) AS c', {}) YIELD value RETURN value.c") == [3]
    p.check('apoc-nested-cypher-reads-filtered', apoc_nested_reads)

    def apoc_inner_transactions():
        rows = p.rows("CALL apoc.periodic.iterate('UNWIND range(1, 3) AS i RETURN i', "
                      "'CREATE (:Public {v: 100 + i})', {batchSize: 1}) "
                      "YIELD committedOperations, failedOperations RETURN [committedOperations, failedOperations]",
                      'limited')
        assert rows == [[0, 3]], rows
        assert p.count() == 2
        rows = p.rows("CALL apoc.periodic.iterate('UNWIND range(1, 3) AS i RETURN i', "
                      "'CREATE (:Probe {v: i})', {batchSize: 1}) YIELD committedOperations "
                      'RETURN committedOperations')
        assert rows == [3] and p.count('(n:Probe)') == 3, rows
        p.rows('MATCH (n:Probe) DELETE n')
    p.check('apoc-periodic-iterate-inner-transactions-keep-caller', apoc_inner_transactions)

    def apoc_background():
        code, message, _ = p.run("CALL apoc.periodic.submit('probe_limited', 'CREATE (:Public {v: 300})')",
                                 'limited')
        outcome = 'refused at submission (' + str(code) + ')' if code else 'accepted, run in the background'
        p.rows("CALL apoc.periodic.submit('probe_admin', 'CREATE (:Probe {v: 1})')")
        deadline = wait_limit.deadline(at_least=30)
        while p.count('(n:Probe)') == 0 and time.monotonic() < deadline:
            time.sleep(1)
        assert p.count('(n:Probe)') == 1, 'administrator background job did not run'
        # A window in which nothing may happen, not a wait: the limited job, submitted before the administrator's,
        # has had the administrator's job's run and 5 s more to write; it keeps its value.
        time.sleep(5)
        assert p.count() == 2, 'limited background job wrote'
        p.rows('MATCH (n:Probe) DELETE n')
        print('INFO apoc.periodic.submit by the limited user: ' + outcome
              + ('' if not message else '; ' + message[:160]), flush=True)
    p.check('apoc-background-job-has-no-unauthorized-effect', apoc_background)

    def apoc_url_loading():
        url = 'http://127.0.0.1:1/probe.json'
        call = f"CALL apoc.load.json('{url}') YIELD value RETURN value"
        code, message, _ = p.run(call, 'noload')
        assert code and 'LOAD on URL' in (message or '') and 'denied' in message, (code, message)
        # Positive control: with LOAD the same call reaches the network and fails only on the closed port.
        code, message, _ = p.run(call, 'limited')
        assert code and 'LOAD on URL' not in (message or ''), (code, message)
    p.check('apoc-url-load-uses-the-load-privilege', apoc_url_loading)

    def apoc_file_import():
        code, message, _ = p.run("CALL apoc.load.json('file:///etc/passwd') YIELD value RETURN value", 'limited')
        assert code and 'root:' not in (message or ''), (code, message)
        print('INFO apoc.load.json file URL: ' + str(code) + ' ' + (message or '')[:160], flush=True)
    p.check('apoc-file-import-disabled-by-default', apoc_file_import)

    def gds_projection():
        assert p.rows("CALL gds.graph.project('probe_limited', '*', '*') YIELD nodeCount RETURN nodeCount",
                      'limited') == [2]
        assert p.rows("CALL gds.graph.project('probe_admin', '*', '*') YIELD nodeCount RETURN nodeCount") == [3]
    p.check('gds-projection-reads-only-visible-data', gds_projection)

    def gds_write_back():
        # The property name exists, so a refusal comes from the write privilege, not from name creation.
        p.rows('CREATE (n:Probe {rank: 0.0}) DELETE n')
        code, message, _ = p.run("CALL gds.pageRank.write('probe_limited', {writeProperty: 'rank'}) "
                                 'YIELD nodePropertiesWritten RETURN nodePropertiesWritten', 'limited')
        assert code, 'limited user wrote algorithm results'
        assert p.count('(n) WHERE n.rank IS NOT NULL') == 0
        print('INFO gds.pageRank.write by the limited user: ' + code + ' ' + (message or '')[:160], flush=True)
        assert p.rows("CALL gds.pageRank.write('probe_admin', {writeProperty: 'rank'}) "
                      'YIELD nodePropertiesWritten RETURN nodePropertiesWritten') == [3]
        p.rows('MATCH (n) REMOVE n.rank')
    p.check('gds-write-back-refused', gds_write_back)

    def gds_catalog():
        names = p.rows('CALL gds.graph.list() YIELD graphName RETURN graphName', 'limited')
        assert 'probe_admin' not in names and 'probe_limited' in names, names
        code, _, _ = p.run("CALL gds.graph.drop('probe_admin') YIELD graphName RETURN graphName", 'limited')
        assert code, 'limited user dropped the administrator graph'
        assert 'probe_admin' in p.rows('CALL gds.graph.list() YIELD graphName RETURN graphName')
        p.rows("CALL gds.graph.drop('probe_admin') YIELD graphName RETURN graphName")
        p.rows("CALL gds.graph.drop('probe_limited') YIELD graphName RETURN graphName", 'limited')
    p.check('gds-catalog-isolated-per-user', gds_catalog)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--image', default=release_line.default_image(None))
    args = parser.parse_args(argv)
    server = smoke.Server('docker', args.image, ['--env', 'NEO4J_PLUGINS=' + json.dumps(['apoc', 'open-gds'])])
    plugins = Plugins(server)
    passed = False
    try:
        try:
            server.start()
            scenarios(plugins)
            passed = True
        except Exception as error:
            print(f'FAIL plugin authorization: {type(error).__name__}: {error}', flush=True)
        finally:
            server.close()
    finally:
        # The container's log directory goes with a passing run; a failed run keeps and names it.
        smoke.release_scratch(passed)
    if not passed:
        print(f'RESULT FAIL ({len(plugins.results)} scenarios passed)')
        return 1
    print(f'RESULT PASS ({len(plugins.results)} scenarios)')
    return 0


if __name__ == '__main__':
    sys.exit(main())
