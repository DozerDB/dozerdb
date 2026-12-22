#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""Run the Maven wrapper for this checkout (scripts/maven.sh calls it with Maven's arguments).

Two things keep concurrent runs apart:

  - Runs in one checkout write the same target/ directories, so they take turns on an exclusive lock that belongs
    to the checkout (maven.lock in its own build directory, scripts/checkout.py). A run that has to wait says so.
  - Runs in different checkouts share only the local repository .build/m2 and do not wait for each other. The
    resolver locks each artifact it reads, downloads or installs there with a file lock, which holds between
    processes (Maven's default lock holds within one JVM only).

While checkouts that run the earlier version of this script remain, a run also holds the machine-wide lock that
version takes, .build/maven.lock, shared (TRANSITION below). The lock is never skipped: a lock file that cannot be
opened or locked stops the run before Maven starts.

On the checkout's own repository, a run that may run tests first provides the Java agents its test JVMs load in that
repository (scripts/jvm_agents.py)."""
import subprocess
import sys

import checkout
import jvm_agents

LOCK = 'maven.lock'
# The earlier version of this script holds .build/maven.lock exclusively for every Maven run of every checkout and
# writes the shared repository without the resolver's file locks. Holding it shared makes a run wait for such a run
# and such a run wait for it, while runs of this version in different checkouts still run beside each other.
# Remove it (and its tests) once both release lines carry this version and no checkout of the earlier one is left,
# and delete the DozerDB artifacts earlier runs installed into the shared repository (.build/m2/org/dozerdb) then.
TRANSITION = checkout.ROOT / '.build' / 'maven.lock'
# DozerDB's own artifacts that a later build resolves from a repository rather than from its reactor (the Browser
# JAR the plugin shades and the standalone archive carries, core and its parent POM that the archive's build takes,
# the upstream modules that build installs) are installed into the checkout's own repository, so that a build never
# packages the artifact another checkout installed meanwhile. Runs that install or package them pass this option.
CHECKOUT_REPOSITORY = '--checkout-repository'
# The phases and goals that write the build's artifacts into the local repository (a goal by the last segment of
# prefix:goal or group:artifact[:version]:goal). Without the option they would write into the shared one, where
# another checkout's run could take them; such a run is refused.
INSTALLING = {'install', 'install-file', 'deploy', 'deploy-file'}
# Maven 3.9's options whose value is the next argument (mvn --help), so that a value is never read as a goal.
VALUED = {'-b', '--builder', '-D', '--define', '-emp', '--encrypt-master-password', '-ep', '--encrypt-password',
          '-f', '--file', '-gs', '--global-settings', '-gt', '--global-toolchains', '-l', '--log-file',
          '-P', '--activate-profiles', '-pl', '--projects', '-rf', '--resume-from', '-s', '--settings',
          '-t', '--toolchains', '-T', '--threads'}


def installs(arguments):
    """Whether the Maven arguments run a phase or goal of INSTALLING."""
    value = False
    for argument in arguments:
        if value:
            value = False
        elif argument in VALUED:
            value = True
        elif not argument.startswith('-') and argument.split(':')[-1] in INSTALLING:
            return True
    return False


def options(arguments):
    """The Maven arguments without their phases and goals."""
    kept, value = [], False
    for argument in arguments:
        if value:
            kept.append(argument)
            value = False
        elif argument.startswith('-'):
            kept.append(argument)
            value = argument in VALUED
    return kept


# The properties that skip every test (surefire and failsafe), so that no test JVM starts.
SKIPPING = {'skipTests', 'maven.test.skip'}


def skips_tests(arguments):
    """Whether the Maven arguments skip the tests (-DskipTests or -Dmaven.test.skip, alone or =true)."""
    defines = [argument[2:] for argument in options(arguments) if argument.startswith('-D') and argument != '-D']
    defines += [value for option, value in zip(arguments, arguments[1:]) if option in ('-D', '--define')]
    for define in defines:
        name, _, value = define.partition('=')
        if name in SKIPPING and value.lower() in ('', 'true'):
            return True
    return False


OWN_REPOSITORY = 'm2'
SHARED = '.build/m2'
# The resolver's named locks, as maven-resolver 1.9.24 names them (the resolver of the Maven 3.9.11 the wrapper
# runs): the factory file-lock locks a file per name, and the name mapper file-gav names one file per artifact
# under .locks in the local repository. A run waits up to the given seconds for an artifact another process is
# downloading or installing (the resolver's default is 30) before it fails.
SHARED_REPOSITORY = ('-Daether.syncContext.named.factory=file-lock',
                     '-Daether.syncContext.named.nameMapper=file-gav',
                     '-Daether.syncContext.named.time=600')


def command(root, arguments, own=None):
    """The Maven command line: the wrapper in batch mode on the shared local repository with its file locks, then
    the caller's arguments, which win where they repeat an option. With own, the checkout's own repository, Maven
    writes there (what it installs and, should the shared repository lack one, what it downloads) and reads the
    shared repository behind it (Maven 3.9's chained local repository: maven.repo.local.tail is read only)."""
    shared = root / SHARED
    repositories = [f'-Dmaven.repo.local={own}', f'-Dmaven.repo.local.tail={shared}'] if own else \
        [f'-Dmaven.repo.local={shared}']
    return [str(root / 'mvnw'), '-B', *repositories, *SHARED_REPOSITORY, *arguments]


def main(arguments, lock=None, transition=TRANSITION, repository=None, run=subprocess.call,
         agents=jvm_agents.provide):
    """Run Maven with arguments under the locks. A first argument --checkout-repository selects the checkout's own
    repository (OWN_REPOSITORY), for every run that installs a DozerDB artifact or packages one from a repository;
    unless the run skips the tests, agents(head, tail, maven, options, run) first provides its test JVM agents there."""
    (checkout.ROOT / '.build').mkdir(exist_ok=True)
    own = arguments[:1] == [CHECKOUT_REPOSITORY]
    if not own and installs(arguments):
        raise SystemExit(f'Maven would install into the shared repository .build/m2: pass {CHECKOUT_REPOSITORY} '
                         'first, so that the artifacts go into this checkout\'s own repository')
    if own:
        arguments = arguments[1:]
        repository = repository or checkout.local(OWN_REPOSITORY)
    lock = lock or checkout.local(LOCK)
    waiting = lambda message: print(f'{message}: another Maven run in this checkout', file=sys.stderr, flush=True)
    earlier = lambda message: print(f'{message}: a Maven run of an earlier build script in a checkout that shares '
                                    '.build', file=sys.stderr, flush=True)
    with checkout.exclusive(lock, waiting), checkout.shared(transition, earlier):
        if own and not skips_tests(arguments):
            agents(repository, checkout.ROOT / SHARED, lambda extra: command(checkout.ROOT, extra, repository),
                   options(arguments), run)
        return run(command(checkout.ROOT, arguments, repository if own else None))


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
