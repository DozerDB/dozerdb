# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The hosts the shipped files name, against the reviewed list scripts/outgoing-hosts.txt.

A server sends to a host its code names, so a release that names a new host, or a component that starts to open
connections, needs somebody to look before it ships. The list holds one reviewed finding per line: component, host,
reason. The component is a jar's name without its version, file:<name> for any other file, or * for a host that is
harmless in every component (a namespace, a documentation link). Two findings are not hosts. CONNECTS stands for code
that opens network connections of its own. A component in WATCHED reports by design and is off by default, so a new use
of the same host would look like the old one: its finding is a fingerprint of its classes, and any change to them asks
for a new review."""
import hashlib
import io
import re
import zipfile

CONNECTS = 'opens-connections'
WATCHED = ('neo4j-udc', 'neo4j-fleet-management')
UNREVIEWED = 'UNREVIEWED'
# A URL's host, behind credentials if it has any.
URL = re.compile(rb'(?:https?|wss?)://(?:[^/@\s"\'<>]{1,200}@)?([A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?)')
# The same without a scheme, as a web page may write it.
WEB_URL = re.compile(rb'["\'`(=]//((?:[A-Za-z0-9-]+\.)+[A-Za-z]{2,})(?=[/"\'`)?:])')
WEB = ('.js', '.css', '.html', '.svg')
# Neo4j's hosts also without a scheme; org.neo4j.io and com.neo4j.* are Java packages.
NEO4J = re.compile(rb'(?<![\w.@/-])((?!org\.|com\.)(?:[a-z0-9-]+\.)+neo4j\.(?:com|io|org))(?![\w.-]*\w)')
CLIENTS = re.compile(rb'(?:java/net/http/HttpClient|java/net/(?:Http)?URLConnection|java/net/(?:Datagram)?Socket|'
                     rb'java/nio/channels/(?:Asynchronous)?(?:Socket|Datagram)Channel|io/netty/bootstrap/Bootstrap|'
                     rb'org/neo4j/driver/GraphDatabase|openStream)(?![A-Za-z])|'
                     rb'org/apache/(?:http|hc)/|okhttp3/|org/eclipse/jetty/client/|com/google/api/client/http')
VERSION = re.compile(r'-\d+\..*$')
# Text for people, build leftovers, fonts and pictures, which no code reads for an address. META-INF/versions holds
# the classes a newer Java runs in place of the others.
IGNORED = re.compile(r'^META-INF/(?!resources/|versions/)|'
                     r'(^|/)[^/]*(?:LICEN[SC]E|License|NOTICE|README)[^/]*(?<!\.class)(?<!\.js)$|'
                     r'\.(map|md|adoc|ttf|otf|eot|woff2?|png|gif|jpe?g|ico|mp4)$')


def component(jar):
    """neo4j-udc for neo4j-udc-2026.11.0.jar."""
    return VERSION.sub('', jar.rsplit('/', 1)[-1].removesuffix('.jar'))


def named(data, web=False):
    """The hosts data names, lower case. The own machine is not one, nor is a variable of minified code or an
    example (http://a/b); a word such as console, the start of a host put together at run time, is."""
    # The plain searches come first because most files hold neither, and they are much faster.
    patterns = [URL] * (b'://' in data) + [NEO4J] * (b'neo4j.' in data) + [WEB_URL] * web
    hosts = {host.decode().lower() for pattern in patterns for host in pattern.findall(data)}
    return {host for host in hosts - {'localhost', '127.0.0.1', '0.0.0.0'} if len(host) > 2}


def scan(name, data):
    """The findings of one shipped file: {(component, host)}. A jar inside a jar is a component of its own."""
    if not name.endswith('.jar'):
        return set() if IGNORED.search(name) else {('file:' + name.rsplit('/', 1)[-1], host) for host in named(data)}
    found, classes, part = set(), hashlib.sha256(), component(name)
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        for entry in sorted(archive.infolist(), key=lambda entry: entry.filename):
            if entry.is_dir() or IGNORED.search(entry.filename):
                continue
            content = archive.read(entry)
            if entry.filename.endswith('.jar'):
                found |= scan(entry.filename, content)
                continue
            found |= {(part, host) for host in named(content, entry.filename.endswith(WEB))}
            if entry.filename.endswith('.class'):
                classes.update(entry.filename.encode() + hashlib.sha256(content).digest())
                if CLIENTS.search(content):
                    found.add((part, CONNECTS))
    if part in WATCHED:
        found.add((part, 'classes-' + classes.hexdigest()[:16]))
    return found


def parse(text):
    """The reviewed list as {(component, host): reason}; ValueError for a line that is not a review."""
    reviewed = {}
    for number, line in enumerate(text.splitlines(), 1):
        if not line.strip() or line.startswith('#'):
            continue
        fields = line.split(None, 2)
        if len(fields) < 3 or UNREVIEWED in fields[2]:
            raise ValueError(f'line {number} gives no reason: {line.strip()}')
        key = (fields[0], fields[1])
        if key in reviewed:
            raise ValueError(f'line {number} repeats {fields[0]} {fields[1]}')
        reviewed[key] = fields[2].strip()
    return reviewed


def compare(found, reviewed):
    """(new, stale): the findings nobody reviewed, and the reviews of something that no longer ships. A stale line
    fails too, because it would let the host return unnoticed."""
    matched = {key if key in reviewed else ('*', key[1]) for key in found}
    new = sorted(key for key in found if key not in reviewed and ('*', key[1]) not in reviewed)
    return new, sorted(set(reviewed) - matched)
