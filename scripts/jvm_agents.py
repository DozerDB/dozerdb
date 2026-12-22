# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The Java agents that the build's test JVMs load, provided in the checkout's own Maven repository.

The upstream parent POM starts every test JVM with -javaagent:${settings.localRepository}/<path of a JAR>. On the
checkout's own repository (scripts/with-maven-lock.py --checkout-repository), settings.localRepository is that
repository, the head of Maven's chained local repository, while the JAR usually sits only in the shared repository
behind it, the tail, which Maven reads but never copies from. A test JVM whose agent JAR is missing does not start,
and the surefire version upstream pins then waits for it without end instead of failing the build.

provide reads the agent paths from the build's effective POM, so no artifact is named here, and before Maven starts
puts each JAR that is missing in the head there: linked (or copied) from the tail, else resolved from the remote
repositories. An agent that still cannot be found stops the run with its path."""
import os
import re
import shutil
import subprocess
import tempfile
from pathlib import Path, PurePosixPath
from xml.etree import ElementTree

# Pinned so that the run never looks up the latest plugin version.
EFFECTIVE_POM = 'org.apache.maven.plugins:maven-help-plugin:3.5.1:effective-pom'
GET = 'org.apache.maven.plugins:maven-dependency-plugin:3.9.0:get'
AGENT = re.compile(r'-javaagent:([^=\s]+)')
# How the parent POMs name the local repository; the effective POM keeps the expression, which Maven resolves only
# when it configures the plugin.
REPOSITORY = '${settings.localRepository}/'
# The caller's options that a run of a goal outside the build (non-recursive, without project selection) keeps.
FORWARDED = {'-o', '--offline', '-s', '--settings', '-gs', '--global-settings'}
VALUED = {'-s', '--settings', '-gs', '--global-settings'}


def named(effective_pom):
    """The agent paths of the effective POM's plugin configurations, sorted; the properties that only define one
    (and may be used by no plugin) are left out."""
    found = set()

    def walk(element):
        if element.tag.rsplit('}', 1)[-1] == 'properties':
            return
        found.update(AGENT.findall(element.text or ''))
        for child in element:
            walk(child)

    walk(ElementTree.parse(effective_pom).getroot())
    return sorted(found)


def coordinates(path):
    """The artifact group:artifact:version:extension[:classifier] of a path in the repository layout."""
    parts = PurePosixPath(path).parts
    if len(parts) < 4:
        raise SystemExit(f'The test JVM agent {path} is not an artifact path of a Maven repository')
    *group, artifact, version, name = parts
    stem = f'{artifact}-{version}'
    if not name.startswith(stem) or name[len(stem):][:1] not in ('-', '.'):
        raise SystemExit(f'The test JVM agent {path} is not an artifact path of a Maven repository')
    rest = name[len(stem) + 1:]
    if name[len(stem)] == '.':
        return f'{".".join(group)}:{artifact}:{version}:{rest}'
    classifier, _, extension = rest.rpartition('.')
    return f'{".".join(group)}:{artifact}:{version}:{extension}:{classifier}'


def forwarded(options):
    """Of the caller's options, those that hold for a goal run outside the build: offline and settings."""
    kept, value = [], False
    for option in options:
        if value:
            kept.append(option)
            value = False
        elif option in FORWARDED:
            kept.append(option)
            value = option in VALUED
    return kept


def link(source, target):
    """Put the file source at target, as a hard link where the file system allows one, else as a copy; target
    appears whole or not at all."""
    target.parent.mkdir(parents=True, exist_ok=True)
    part = target.with_name(f'.{target.name}.{os.getpid()}.part')
    part.unlink(missing_ok=True)
    try:
        os.link(source, part)
    except OSError:
        shutil.copyfile(source, part)
    os.replace(part, target)


def provide(head, tail, maven, options, run=subprocess.call):
    """Make every agent JAR the build's test JVMs load from the head repository exist there. maven(arguments) is the
    Maven command line on the head and the tail; options are the caller's Maven options (no goals), so that the
    effective POM is that of the run's projects and profiles."""
    with tempfile.TemporaryDirectory() as directory:
        effective = Path(directory) / 'effective-pom.xml'
        if run(maven(['-q', *options, EFFECTIVE_POM, f'-Doutput={effective}'])) != 0 or not effective.is_file():
            raise SystemExit('The effective POM, which names the test JVM agents, could not be written; '
                             'see the Maven output above')
        agents = named(effective)
    for agent in agents:
        if agent.startswith(REPOSITORY):
            relative = agent[len(REPOSITORY):]
        elif '{' in agent:
            raise SystemExit(f'The test JVM agent {agent} names an expression that is resolved only during the build; '
                             'it cannot be checked before Maven starts')
        elif Path(agent).is_relative_to(head):
            relative = Path(agent).relative_to(head).as_posix()
        elif Path(agent).is_file():
            continue
        else:
            raise SystemExit(f'The test JVM agent {agent} does not exist; a test JVM would not start')
        target = head / relative
        if target.is_file():
            continue
        if (tail / relative).is_file():
            link(tail / relative, target)
            continue
        artifact = coordinates(relative)
        run(maven(['-q', '-N', *forwarded(options), GET, f'-Dartifact={artifact}', '-Dtransitive=false']))
        if not target.is_file():
            raise SystemExit(f'The test JVM agent {target} is missing: it is in neither {head} nor {tail}, and '
                             f'resolving {artifact} did not put it there; a test JVM would not start')
