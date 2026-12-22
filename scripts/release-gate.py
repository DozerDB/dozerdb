#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The release gate: every release check of this line, one stack, one result table.

Usage: python3 scripts/release-gate.py [--image IMAGE | --published] [--manifest release-line.toml] [--hold]

Reads the line manifest (release-line.toml at the repository root: release line, Neo4j tag, DozerDB version,
published and local image, and every check with its switch) and checks its versions against
distribution/config.json. Then it runs each enabled check (scripts/release_checks.py defines them; --help lists
them in their order) as its own process and reads its exit status and its last RESULT line. The stack checks run last, against one stack: stack (the stack
is up and DozerDB answers Cypher), stack-metrics, and the flows, which assert the database metrics lifecycle
through the stack's Prometheus when stack-metrics is on.

The stack (DozerDB from IMAGE with every metric, Prometheus scraping it, Graphite receiving from it) runs as
the Compose project dozerdb-gate-<run id> with host ports on 127.0.0.1 that Docker assigns (Bolt's, which the
server advertises, picked free and picked again when another process takes it first); it starts once for the
stack checks and is removed with its volumes afterwards, on failure and on Ctrl-C too, and the gate fails if
anything of the project remains. Its containers reach each other on the project network and the checks reach
them through the published ports, so macOS and Linux behave alike; the metrics check keeps its own host
networking per platform. A check disabled in the manifest is listed as SKIP and does not fail the run, except a
security row (the enterprise-security acceptance checks release_checks.py marks) on a line whose manifest sets
security_acceptance = true: that row fails. A security row that prints a SKIP line for any probe fails too. When
any OIDC lane is on, the stack also starts the isolated OIDC fixture (scripts/oidc_fixture.py: Keycloak and a TLS
DozerDB with seeded identities) and removes it with the stack.

Each check's output goes to .build/logs/release-gate/<run id>/<check>.log (the stack's Compose output and
container logs to stack.log), the table to report.txt there, and the run's evidence to evidence.json there: the
private and upstream commits, the distribution, image and dependency identities, the non-secret profile, and per
row the expected and actual outcome, timing, scenario names and counts (never a probe's detail), with the evidence
files the checks wrote copied to evidence/ beside it. Exit status 0 and `RESULT PASS` mean every
enabled check passed; `RESULT FAIL (...)` names the failed ones. The image under test is the manifest's
local_image, the line's latest local build (scripts/docker-build.py tags it), or the one local build the environment
variable DOZERDB_LOCAL_IMAGE names, which the same variable had scripts/docker-build.py tag (checkouts that build
and gate at the same time each use a tag of their own); --published tests the manifest's image, the pushed tag of
the version, and --image any other. --published also checks the floating tags the push
moved (the manifest's Docker series and, on the calendar line, latest; scripts/docker-build.py derives them): its
first row, floating-tags, resolves each through the Docker Hub registry and fails, naming the tag, unless it has
the exact image's digest. --hold leaves the stack running after the checks
until Ctrl-C, for the Browser, Prometheus and Graphite by hand.

There is no option for the release version: the version under test is the checkout's, the manifest's
dozerdb_version that the gate checks against distribution/config.json, because the plugin, distribution and JAR
checks test the artifacts built from this checkout. The image is the one part that can come from elsewhere, and
--image or --published names it; another release is tested from a checkout of its tag.

Every row has a time limit, a liveness bound and never a product check: its base limit in
scripts/release_checks.py times the time factor (--time-factor, else the environment variable
DOZERDB_GATE_TIME_FACTOR, else 1). A factor other than 1 also scales the wait limit the checks inherit
(DOZERDB_WAIT_LIMIT_SECONDS, scripts/wait_limit.py) unless that is set by hand. A row still running at its limit
first has its processes and containers recorded at the end of its log (the check's process tree, and per container
of the row its state and last log lines), then is stopped and fails with how far it got: its PASS, FAIL and SKIP
lines so far, its last check line and how long its output had been quiet, so that a hang is told from slowness.
"""
import argparse
from dataclasses import dataclass, replace
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shlex
import signal
import subprocess
import sys
import time
import traceback
import urllib.error
import urllib.parse
import urllib.request
import uuid

from release_checks import CHECKS, Context, Outcome, outcome
import release_checks
from release_line import LOCAL_IMAGE_VARIABLE, MANIFEST, ROOT, ManifestError, checked_manifest, read_config
import host_ports
import smoke
import wait_limit

STACK = ROOT / 'scripts/stack/compose.yaml'


@dataclass(frozen=True)
class Row:
    """One line of the result table: a check, its outcome, how long it ran and where its output is."""
    name: str
    outcome: Outcome
    seconds: float = None
    log: Path = None
    started: str = None  # when it started, UTC, ISO 8601
    limit: int = None  # its time limit in seconds, for a check
    quiet: float = None  # the longest time its output did not grow, in seconds, for a check
    quiet_limit: int = None  # its quiet limit in seconds, for a check


def failed(rows):
    return [row.name for row in rows if row.outcome.status == 'FAIL']


def report(rows):
    """The result table and the RESULT line: PASS when no check failed (a skipped check does not fail the run)."""
    width = max(len('CHECK'), *(len(row.name) for row in rows)) + 2
    lines = ['CHECK'.ljust(width) + 'RESULT' + 'TIME'.rjust(7) + '  LOG']
    for row in rows:
        seconds = '-' if row.seconds is None else f'{round(row.seconds)}s'
        where = [shown(row.log)] if row.log else []
        where += [row.outcome.detail] if row.outcome.detail else []
        lines.append(row.name.ljust(width) + row.outcome.status.ljust(6) + seconds.rjust(7) + '  ' + '  '.join(where))
    names = failed(rows)
    lines.append('RESULT ' + (f'FAIL ({", ".join(names)})' if names else 'PASS'))
    return '\n'.join(lines)


class NotReady(Exception):
    """A bounded wait ended without the answer it waited for."""


def wait_until(probe, seconds, what, clock=time.monotonic, sleep=time.sleep, interval=1.0):
    """Call probe until it returns instead of raising, sleeping interval between calls, never past the deadline;
    then raise NotReady naming what was awaited and the probe's last error."""
    deadline = clock() + seconds
    while True:
        try:
            return probe()
        except Exception as exc:  # any failure of a probe means not ready yet; the last one is reported
            last = exc
        remaining = deadline - clock()
        if remaining <= 0:
            raise NotReady(f'{what} not ready after {seconds} s: {str(last).strip() or type(last).__name__}')
        sleep(min(interval, remaining))


@dataclass(frozen=True)
class Ports:
    """The host ports the stack publishes on 127.0.0.1: Bolt picked free for the run, the others assigned by
    Docker at the start (prometheus and graphite None without the metrics profile)."""
    http: int
    bolt: int
    prometheus: int
    graphite: int


def run_id(now, token):
    """A run id: UTC start time and a random token; names the Compose project and the log directory."""
    return time.strftime('%Y%m%d-%H%M%S', time.gmtime(now)) + '-' + token


def project_name(run):
    return f'dozerdb-gate-{run}'


def compose_command(project, metrics, *arguments):
    """A docker compose (v2) command on the checked-in stack; the metrics profile adds Prometheus and Graphite."""
    profile = ['--profile', 'metrics'] if metrics else []
    return ['docker', 'compose', '--project-name', project, '--file', str(STACK), *profile, *arguments]


DOWN = ('down', '--volumes', '--remove-orphans', '--timeout', '30')


def leftovers(project, list_ids):
    """What of the project still exists, one 'kind: ids' entry per kind that has any. Compose labels every
    container, volume and network it creates with its project; list_ids(command) runs a docker listing command
    and returns the ids it prints."""
    label = f'label=com.docker.compose.project={project}'
    listings = {'containers': ['docker', 'ps', '--all', '--quiet', '--filter', label],
                'volumes': ['docker', 'volume', 'ls', '--quiet', '--filter', label],
                'networks': ['docker', 'network', 'ls', '--quiet', '--filter', label]}
    found = {kind: list_ids(command) for kind, command in listings.items()}
    return [f'{kind}: {" ".join(ids)}' for kind, ids in found.items() if ids]


def stack_environment(image, password, bolt, metrics):
    """The variables the stack definition interpolates: the Bolt host port is the only one picked in advance.
    STACK_METRICS empty leaves every metrics setting empty, and the image's entrypoint writes no setting for an
    empty NEO4J_* variable."""
    return {'DOZERDB_IMAGE': image, 'DOZERDB_PASSWORD': password, 'DOZERDB_BOLT_PORT': str(bolt),
            'STACK_METRICS': 'on' if metrics else ''}


def required(check, manifest):
    """Whether the line requires the check to run and pass whatever its switch says: a security row on a line whose
    manifest sets security_acceptance = true."""
    return check.security and manifest.security_acceptance


def skipped(check, manifest):
    """The row of a check switched off in the manifest: SKIP, except a required check (required()), which fails, so
    that switching a security check off can never pass the run."""
    if required(check, manifest):
        return Row(check.name, Outcome('FAIL', f'switched off in {manifest.source}, but the line requires security '
                                               'acceptance'))
    return Row(check.name, Outcome('SKIP', f'disabled in {manifest.source}'))


def crashed(exc):
    """The outcome of a check, a stack start or a teardown that raised instead of finishing."""
    return Outcome('FAIL', f'crashed: {type(exc).__name__}: {exc}')


NOT_RUN = 'not run: the stack is not ready'


def run_all(manifest, image, execute, open_stack, hold=None):
    """Run every enabled check in order, the stack checks last against one stack, and return the rows.

    execute(check, context) runs one check and returns its row. open_stack(metrics) returns the stack without
    starting anything, an object with start() (start it and return the rows of its readiness: stack, and the
    Readiness checks of release_checks it judges), context and close() (remove it and return what the teardown
    left behind). hold(rows, stack), when given, runs after the checks while the stack is up. A check, a stack
    start or a teardown that raises is a failed row and the run goes on. Ctrl-C stops the run; the stack is
    removed whatever happens."""
    def run(check, context):
        try:
            return execute(check, context)
        except Exception as exc:  # whatever one check does, the others still run and the table is printed
            return Row(check.name, crashed(exc))

    rows = []
    try:
        for check in CHECKS:
            if check.stack:
                continue
            rows.append(run(check, Context(image=image, gds_version=manifest.gds_version)) if manifest.checks[check.name]
                        else skipped(check, manifest))
        stack_checks = [check for check in CHECKS if check.stack]
        if not any(manifest.checks[check.name] for check in stack_checks):
            return rows + [skipped(check, manifest) for check in stack_checks]
        stack = None
        try:
            try:
                stack = open_stack(manifest.checks['stack-metrics'])
                readiness = {row.name: row for row in stack.start()}
            except Exception as exc:
                readiness = {'stack': Row('stack', crashed(exc))}
            rows.append(readiness['stack'])
            ready = readiness['stack'].outcome.status == 'PASS'
            for check in stack_checks:
                if not manifest.checks[check.name]:
                    rows.append(skipped(check, manifest))
                elif check.name in readiness:  # judged while the stack started
                    rows.append(readiness[check.name])
                elif ready:
                    rows.append(run(check, stack.context))
                else:
                    rows.append(Row(check.name, Outcome('FAIL', NOT_RUN)))
            if hold and stack:
                hold(rows, stack)
        finally:
            try:
                leftovers = stack.close() if stack else []
                if leftovers:
                    rows.append(Row('teardown', Outcome('FAIL', 'left ' + '; '.join(leftovers))))
            except Exception as exc:
                rows.append(Row('teardown', crashed(exc)))
    except KeyboardInterrupt:
        rows.append(Row('interrupted', Outcome('FAIL', 'stopped by Ctrl-C or SIGTERM')))
    return rows


JOB = 'neo4j'
PROMETHEUS_HEAP = 'neo4j_dbms_vm_heap_used'
GRAPHITE_PREFIX = 'neo4j'


def prometheus_problem(targets, heap):
    """What keeps Prometheus from being ready, given its /api/v1/targets answer and its answer to a query for the
    heap gauge; None when the neo4j job's target is up and the gauge has a series."""
    active = [t for t in targets['data']['activeTargets'] if t['labels'].get('job') == JOB]
    if not active:
        return f'no target of job {JOB} yet'
    if active[0]['health'] != 'up':
        return f"target {active[0]['labels']['instance']} {active[0]['health']}: {active[0].get('lastError', '')}"
    if not heap['data']['result']:
        return f'no {PROMETHEUS_HEAP} series yet'
    return None


def graphite_problem(found):
    """What keeps Graphite from being ready, given its find API's answer for the metric prefix's children; None
    when it stores series from DozerDB. Carbon creates a series when its first value arrives, and at most 50 new
    ones a minute, so with every metric on a particular series may take minutes to appear: any one will do."""
    return None if found else f'no series under {GRAPHITE_PREFIX}. stored yet'


SCENARIO_LINE = re.compile(r'^(PASS|FAIL|SKIP)\s+(.*)$')
MEASURE_LINE = re.compile(r'^MEASURE\s+(\S+)\s+(-?[0-9.]+)\b')
EVIDENCE_LINE = re.compile(r'^EVIDENCE\s+(\S.*)$')


def scenarios(text):
    """What a check's log says it proved, for the evidence: per PASS, FAIL or SKIP line its status and scenario name,
    the text before the first ': ' (a probe's detail, which can name paths and values, is left out), with the counts
    per status; the MEASURE lines' timings; and the evidence files the check wrote (its EVIDENCE lines)."""
    counts, names, measurements, files = {'PASS': 0, 'FAIL': 0, 'SKIP': 0}, [], {}, []
    for line in (line.strip() for line in text.splitlines()):
        if match := SCENARIO_LINE.match(line):
            status, rest = match.groups()
            counts[status] += 1
            names.append(f'{status} {rest.split(": ", 1)[0].strip()[:160]}')
        elif match := MEASURE_LINE.match(line):
            measurements[match.group(1)] = float(match.group(2))
        elif match := EVIDENCE_LINE.match(line):
            files.append(match.group(1).strip())
    return {'counts': counts, 'scenarios': names, 'measurements': measurements, 'files': files}


def progress(text):
    """How far a check got by its log: the count of its PASS, FAIL and SKIP lines and its last such line (None when
    it printed none)."""
    counts, last = {'PASS': 0, 'FAIL': 0, 'SKIP': 0}, None
    for line in (line.strip() for line in text.splitlines()):
        if match := SCENARIO_LINE.match(line):
            counts[match.group(1)] += 1
            last = line
    return counts, last


def done_so_far(reached):
    """How far a stopped check got, from progress(): its counts and its last check line."""
    counts, last = reached
    if last is None:
        return 'no check line yet'
    return (f"{counts['PASS']} PASS, {counts['FAIL']} FAIL, {counts['SKIP']} SKIP so far, "
            f"last: {last.split(': ', 1)[0][:160]}")


def limit_detail(limit, base, factor, reached, quiet):
    """The detail of a row stopped at its time limit: the limit (with its base and factor when scaled), how far the
    check got (progress()) and for how long its output had been quiet."""
    scaled = '' if factor == 1 else f' ({base} s x {factor:g})'
    return (f'stopped after its time limit of {limit} s{scaled}; {done_so_far(reached)}; output quiet for '
            f'{round(quiet)} s before the stop; process and container state in its log')


def quiet_detail(quiet, quiet_limit, factor, limit, reached):
    """The detail of a row stopped because its output was quiet for its quiet limit (with its base when scaled):
    for how long, that its time limit was not reached, and how far the check got (progress())."""
    scaled = '' if factor == 1 else f', {quiet_limit / factor:g} s x {factor:g}'
    return (f'stopped after its output was quiet for {round(quiet)} s (quiet limit {quiet_limit} s{scaled}), '
            f'{limit} s time limit not reached; {done_so_far(reached)}; process and container state in its log')


def descendants(listing, root):
    """The lines 'pid elapsed command' of a process and all its descendants, from ps -A -o pid=,ppid=,etime=,command=
    output, parents before their children."""
    processes, children = {}, {}
    for line in listing.splitlines():
        fields = line.split(None, 3)
        if len(fields) < 4 or not fields[0].isdigit() or not fields[1].isdigit():
            continue
        pid, parent = int(fields[0]), int(fields[1])
        processes[pid] = f'{pid} {fields[2]} {fields[3]}'
        children.setdefault(parent, []).append(pid)
    found, pending = [], [root] if root in processes else []
    while pending:
        pid = pending.pop(0)
        found.append(processes[pid])
        pending[:0] = sorted(children.get(pid, []))
    return found


DOCKER_TIME = re.compile(r'^(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.(\d+))?(Z|[+-]\d\d:\d\d)$')


def docker_time(text):
    """A Docker timestamp (nanoseconds, Z or an offset) as an aware datetime."""
    match = DOCKER_TIME.match(text)
    if not match:
        raise ValueError(f'not a Docker timestamp: {text!r}')
    whole, fraction, zone = match.groups()
    return datetime.fromisoformat(f'{whole}.{(fraction or "0")[:6].ljust(6, "0")}'
                                  f'{"+00:00" if zone == "Z" else zone}')


def created_since(inspected, started):
    """The containers of a docker inspect answer created at or after started (ISO 8601 with offset)."""
    since = datetime.fromisoformat(started)
    return [entry for entry in inspected if docker_time(entry['Created']) >= since]


def container_line(entry):
    state = entry['State']
    health = state.get('Health', {}).get('Status')
    return (entry['Name'].lstrip('/') + f": {state['Status']}" + (f', health {health}' if health else '')
            + f", exit code {state['ExitCode']}, started {state['StartedAt']}, image {entry['Config']['Image']}")


LOG_TAIL = 40
# The stack services whose logs the gate records (Stack.close); the OIDC fixture's containers keep theirs private.
RECORDED_SERVICES = ('dozerdb', 'prometheus', 'graphite')


def limit_state(pid, context, started, run=subprocess.run, secrets=()):
    """The state of a check at its time limit, before it is stopped, as text for its log: its process tree, and
    each of its containers with its state and last LOG_TAIL log lines. A stack check's containers are those of the
    stack's Compose project, with logs only for RECORDED_SERVICES; another check's those of the image under test
    created since the row started (a gate tests one image, which another gate running beside it does not use).
    The stack password and every secret given are redacted from the whole text."""
    return redact(unredacted_state(pid, context, started, run), (smoke.PASSWORD, *secrets))


def unredacted_state(pid, context, started, run):
    def output(command):
        try:
            result = run(command, capture_output=True, text=True, timeout=wait_limit.request())
            if result.returncode:
                return f'unavailable: exit {result.returncode}: {result.stderr}'
            return result.stdout
        except Exception as exc:
            return f'unavailable: {type(exc).__name__}: {exc}'

    lines = [f'# time limit reached at {utc_now()}: state before the stop', '## processes (pid, elapsed, command)']
    listing = output(['ps', '-A', '-o', 'pid=,ppid=,etime=,command='])
    lines += descendants(listing, pid) or [listing.strip() or 'none found']
    lines.append('## containers of this row')
    selector = (f'label=com.docker.compose.project={context.project}' if context.project
                else f'ancestor={context.image}')
    ids = output(['docker', 'ps', '--all', '--quiet', '--no-trunc', '--filter', selector])
    if ids.startswith('unavailable'):
        return '\n'.join(lines + [ids.strip()]) + '\n'
    inspected = []
    if ids.split():
        answer = output(['docker', 'inspect', *ids.split()])
        try:
            inspected = json.loads(answer)
        except ValueError:
            return '\n'.join(lines + [answer.strip()]) + '\n'
    own = inspected if context.project else created_since(inspected, started)
    if not own:
        lines.append(f'no container of this row ({selector})')
    for entry in own:
        name = entry['Name'].lstrip('/')
        lines.append(container_line(entry))
        service = (entry['Config'].get('Labels') or {}).get('com.docker.compose.service')
        if context.project and service not in RECORDED_SERVICES:
            continue
        lines.append(f'### last {LOG_TAIL} log lines of {name}')
        try:
            logs = run(['docker', 'logs', '--tail', str(LOG_TAIL), name], stdout=subprocess.PIPE,
                       stderr=subprocess.STDOUT, text=True, timeout=wait_limit.request()).stdout
        except Exception as exc:
            logs = f'unavailable: {type(exc).__name__}: {exc}'
        lines += logs.rstrip('\n').splitlines()
    return '\n'.join(lines) + '\n'


def expected_status(name, manifest):
    """What a row should show: PASS for a check switched on (and for any row that is not a check: the stack, its
    readiness and teardown), SKIP for a check switched off, except a security row a line requires, which must pass."""
    check = next((check for check in CHECKS if check.name == name), None)
    if check is None or manifest.checks.get(name, True):
        return 'PASS'
    return 'PASS' if required(check, manifest) else 'SKIP'


def evidence_document(run, manifest, image, rows, logged, identities, secrets=()):
    """The run's evidence: identities (commits, artifacts, image, dependencies, profile), the manifest's switches and
    one entry per row with its expected and actual outcome, timing and what its log says it proved (scenarios(),
    given as logged[name] for the rows whose log is their own). Every secret given is redacted wherever it appears."""
    security = {check.name for check in CHECKS if check.security}
    entries = []
    for row in rows:
        entry = {'name': row.name, 'security': row.name in security, 'expected': expected_status(row.name, manifest),
                 'actual': row.outcome.status, 'detail': row.outcome.detail, 'started': row.started,
                 'seconds': None if row.seconds is None else round(row.seconds, 1),
                 'limit': row.limit, 'quiet': None if row.quiet is None else round(row.quiet, 1),
                 'quietLimit': row.quiet_limit, 'log': shown(row.log) if row.log else None}
        entry.update(logged.get(row.name, {}))
        entries.append(entry)
    names = failed(rows)
    document = {'schema': 1, 'run': run, 'release': release_name(manifest), 'line': manifest.line,
                'manifest': manifest.source, 'securityAcceptance': manifest.security_acceptance, 'image': image,
                'checks': manifest.checks, **identities, 'rows': entries,
                'unexpected': [entry['name'] for entry in entries if entry['actual'] != entry['expected']],
                'result': 'FAIL (' + ', '.join(names) + ')' if names else 'PASS'}
    return json.loads(redact(json.dumps(document, indent=2), secrets))


def redact(text, secrets):
    """JSON text with every secret given replaced by [redacted], as it appears inside a JSON string."""
    for secret in secrets:
        if secret:
            text = text.replace(json.dumps(secret)[1:-1], '[redacted]')
    return text


# A secret-bearing name: a setting named so is masked whole, an option so named inside a value (such as a JVM
# -D...Password=) has its value masked.
SECRET_NAME = re.compile(r'password|secret', re.IGNORECASE)
SECRET_OPTION = re.compile(r'([^\s;=]*(?:password|secret)[^\s;=]*=)[^\s;]+', re.IGNORECASE)


def security_database_profile(compose_text):
    """The security fixture's DozerDB settings as scripts/stack/compose.yaml declares them: the non-secret profile
    of the TLS acceptance server (variable references as written; the initial password setting left out, and every
    password or secret masked, even a fixed test one)."""
    settings, inside = {}, False
    for line in compose_text.splitlines():
        if re.match(r'^  \S', line):
            inside = line.strip() == 'security-db:'
        elif inside and (match := re.match(r'^\s+(NEO4J_\w+):\s*(.*)$', line)) and match.group(1) != 'NEO4J_AUTH':
            name, value = match.group(1), match.group(2).strip().strip('"')
            settings[name] = '[masked]' if SECRET_NAME.search(name) else SECRET_OPTION.sub(r'\1[masked]', value)
    return settings


def fixture_secrets(config):
    """Every credential an OIDC fixture's private state holds (its private.json): the identities' passwords, the
    client secrets and the native passwords, for redaction from the evidence."""
    return [value for key in ('userPasswords', 'secrets', 'native') for value in config.get(key, {}).values()]


# Everything below runs processes and containers; the functions above are pure and unit-tested.

LOGS = ROOT / '.build/logs/release-gate'


def announce(row):
    """Print a row as soon as it is known, as the run goes on: status, name, time and detail."""
    took = '' if row.seconds is None else f' ({round(row.seconds)} s)'
    print(f'{row.outcome.status} {row.name}{took}{": " + row.outcome.detail if row.outcome.detail else ""}',
          flush=True)


def shown(path):
    """A path as the gate prints it: relative to the repository when it lies inside."""
    return path.relative_to(ROOT).as_posix() if path.is_relative_to(ROOT) else str(path)


def stop(process):
    """Ask a check's process group to stop (the release scripts clean up their containers on SIGTERM), then kill."""
    try:
        os.killpg(process.pid, signal.SIGTERM)
        process.wait(timeout=wait_limit.seconds(at_least=90))
    except ProcessLookupError:
        pass
    except subprocess.TimeoutExpired:
        os.killpg(process.pid, signal.SIGKILL)
        process.wait()


class QuietWatch:
    """How long a running check's output has not grown: given the log's size from time to time (sample), it keeps
    the time of the last growth and the longest time between two growths. The times are a monotonic clock's."""

    def __init__(self, size, now):
        self.size, self.changed, self.longest = size, now, 0.0

    def sample(self, size, now):
        if size != self.size:
            self.longest = max(self.longest, now - self.changed)
            self.size, self.changed = size, now

    def quiet_for(self, now):
        """For how long the output has not grown, as of the last sample."""
        return now - self.changed

    def end(self, size, now):
        """The check ended: the quiet time still going on counts too."""
        self.sample(size, now)
        self.longest = max(self.longest, now - self.changed)


# How often the gate looks at a running check's log, in seconds: the resolution of the quiet times it measures.
QUIET_SAMPLE = 2.0


def run_logged(command, log, timeout, env=None, at_limit=None, quiet=None, watch=None, sample=QUIET_SAMPLE):
    """Run a command from the repository root with its output appended to log; return its exit status, or None
    when it was stopped: at its time limit (timeout), or, with quiet, once its log had not grown for quiet seconds.
    Before the stop at_limit(process) runs when given; the process is stopped even when at_limit raises, and that
    error goes to the log. Ctrl-C stops it too before propagating. watch, a dict, receives 'quiet' (the longest
    time the log did not grow, in seconds, to the resolution of sample) and, for a stopped command, 'stopped'
    ('limit' or 'quiet'; set before at_limit runs)."""
    watch = {} if watch is None else watch
    with log.open('a') as out:
        out.write(f'$ {shlex.join(command)}\n')
        out.flush()
        process = subprocess.Popen(command, cwd=ROOT, stdout=out, stderr=subprocess.STDOUT,
                                   env={**os.environ, 'PYTHONUNBUFFERED': '1', **(env or {})},
                                   start_new_session=True)  # its own group: Ctrl-C reaches it as SIGTERM, below
        started = time.monotonic()
        output = QuietWatch(log.stat().st_size, started)
        try:
            while True:
                now = time.monotonic()
                ends = [started + timeout] + ([output.changed + quiet] if quiet is not None else [])
                try:
                    status = process.wait(timeout=max(0.0, min(sample, min(ends) - now)))
                except subprocess.TimeoutExpired:
                    now = time.monotonic()
                    output.sample(log.stat().st_size, now)
                    if now - started >= timeout:
                        watch['stopped'] = 'limit'
                    elif quiet is not None and output.quiet_for(now) >= quiet:
                        watch['stopped'] = 'quiet'
                    else:
                        continue
                    output.end(output.size, now)
                    watch['quiet'] = output.longest
                    try:
                        if at_limit:
                            at_limit(process)
                    except Exception:  # a failed capture must not leave the check running beside the next rows
                        reached = 'quiet' if watch['stopped'] == 'quiet' else 'time'
                        out.write(f'\n# {reached} limit reached: state capture failed\n')
                        traceback.print_exc(file=out)
                        out.flush()
                    finally:
                        stop(process)
                    return None
                output.end(log.stat().st_size, time.monotonic())
                watch['quiet'] = output.longest
                return status
        except BaseException:
            stop(process)
            raise


def quiet_note(factor, waits):
    """The quiet limit of the rows that follow the one rule and, by name, of each row with a base of its own."""
    timed = [check for check in release_checks.CHECKS if isinstance(check, release_checks.Check)]
    common = release_checks.quiet_limit(next(check for check in timed if check.quiet is None), factor, waits)
    own = ', '.join(f'{check.name} {release_checks.quiet_limit(check, factor, waits)} s'
                    for check in timed if check.quiet is not None)
    return f'a row quiet for {common} s is stopped' + (f' ({own})' if own else '')


def execute(check, context, logs, factor=1, secrets=tuple, waits=None):
    """Run one check with its output in its own log, within its time limit (its base limit times factor) and its
    quiet limit (release_checks.quiet_limit, with the run's wait limit waits, the environment's by default), and
    return its row; a check that cannot be run fails with the error in its log. A check still running at its time
    limit, or quiet for its quiet limit, has its state recorded in its log before it is stopped, with the secrets
    secrets() returns then (the stack's fixture credentials) redacted."""
    log = logs / f'{check.name}.log'
    started = time.monotonic()
    began = utc_now()
    limit = release_checks.limit(check, factor)
    quiet = release_checks.quiet_limit(check, factor, wait_limit.seconds() if waits is None else waits)
    reached, watch = {}, {}

    def at_limit(process):
        reached['progress'] = progress(log.read_text(errors='replace'))
        reached['quiet'] = max(0.0, time.time() - log.stat().st_mtime)
        state = limit_state(process.pid, context, began, secrets=secrets())
        with log.open('a') as out:
            if watch.get('stopped') == 'quiet':
                out.write(f'\n# output quiet for the quiet limit of {quiet} s; the state follows\n')
            out.write('\n' + state)

    try:
        command = check.command(replace(context, logs=str(logs)))
        print(f'RUN  {check.name}: {shlex.join(command)} > {shown(log)}', flush=True)
        status = run_logged(command, log, limit, at_limit=at_limit, quiet=quiet, watch=watch)
        if status is None and watch.get('stopped') == 'quiet':
            result = Outcome('FAIL', quiet_detail(watch.get('quiet', quiet), quiet, factor, limit,
                                                  reached.get('progress', ({}, None))))
        elif status is None:
            result = Outcome('FAIL', limit_detail(limit, check.timeout, factor,
                                                  reached.get('progress', ({}, None)), reached.get('quiet', 0)))
        else:
            result = outcome(log.read_text(errors='replace'), status, check.result_line, check.security)
        if result.status == 'PASS' and check.stack and check.without_prometheus and not context.prometheus_url:
            result = Outcome('PASS', f'{check.without_prometheus}: stack-metrics off')
    except Exception as exc:
        with log.open('a') as out:
            traceback.print_exc(file=out)
        result = crashed(exc)
    row = Row(check.name, result, time.monotonic() - started, log, began, limit, watch.get('quiet'), quiet)
    announce(row)
    return row


def utc_now():
    return datetime.now(timezone.utc).isoformat(timespec='seconds')


def output_of(*command):
    """A command's output, stripped, for the evidence; what failed instead when it cannot run."""
    try:
        result = subprocess.run(command, cwd=ROOT, capture_output=True, text=True, timeout=wait_limit.seconds())
        if result.returncode:
            return f'unavailable: exit {result.returncode}'
        return (result.stdout or result.stderr).strip()
    except (OSError, subprocess.SubprocessError) as exc:
        return f'unavailable: {type(exc).__name__}'


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest() if path.is_file() else None


def identities(image, manifest):
    """What the run tested, for the evidence: the private and upstream commits, the release artifacts' checksums,
    the image's content identity, the pinned dependencies and the non-secret profile."""
    config = read_config()
    try:
        info = json.loads(output_of('docker', 'image', 'inspect', image))[0]
        image_identity = {key: info.get(key) for key in ('Id', 'RepoDigests', 'Created', 'Architecture', 'Os')}
    except (ValueError, IndexError, KeyError):
        image_identity = {'Id': None, 'error': f'docker image inspect {image} failed'}
    artifacts = {}
    for checksum in sorted((ROOT / 'distribution/target').glob('*.sha256')):
        artifacts[checksum.name.removesuffix('.sha256')] = checksum.read_text().split()[0]
    compose = STACK.read_text()
    java = Path(os.environ.get('JAVA_HOME', '/nonexistent')) / 'bin/java'
    package = json.loads((ROOT / 'package.json').read_text())
    from oidc_fixture import KEYCLOAK, fingerprint
    return {
        'private': {'commit': output_of('git', 'rev-parse', 'HEAD'),
                    'branch': output_of('git', 'rev-parse', '--abbrev-ref', 'HEAD'),
                    'changedPaths': len([line for line in output_of('git', 'status', '--porcelain').splitlines()
                                         if line and not line.startswith('unavailable')])},
        'upstream': {key: config.get(key) for key in ('repository', 'tag', 'commit')},
        'distribution': {'version': manifest.distribution_version, 'artifacts': artifacts},
        'imageIdentity': image_identity,
        'dependencies': {
            'composeImages': sorted(set(re.findall(r'^\s+image:\s*(.+?)\s*$', compose, re.M))),
            'keycloak': KEYCLOAK, 'playwright': {**package.get('dependencies', {}),
                                                 **package.get('devDependencies', {})}.get('playwright'),
            'node': output_of('node', '--version'), 'python': sys.version.split()[0],
            'java': output_of(str(java), '-version').splitlines()[0] if java.exists() else 'unavailable: JAVA_HOME',
            'docker': output_of('docker', 'version', '--format', '{{.Server.Version}}'),
            'compose': output_of('docker', 'compose', 'version', '--short')},
        'profile': {'files': {name: sha256(ROOT / name) for name in (
                        MANIFEST.name, 'distribution/config.json', 'scripts/stack/compose.yaml',
                        'scripts/release_checks.py', 'scripts/oidc_fixture.py')},
                    'oidcFixtureFingerprint': fingerprint(),
                    'securityDatabase': security_database_profile(compose)},
    }


def collect(rows, logs, secrets=()):
    """Per row whose log is its own (a check's), what that log says it proved; the evidence files it names are
    copied to evidence/ in the run's log directory with every secret given redacted, and their copies' paths replace
    the originals'."""
    logged = {}
    for row in rows:
        if not row.log or row.log.name != f'{row.name}.log' or not row.log.is_file():
            continue
        found = scenarios(row.log.read_text(errors='replace'))
        copies = []
        for index, source in enumerate(found['files']):
            source = Path(source)
            if source.is_file():
                target = logs / 'evidence' / f'{row.name}{"-" + str(index + 1) if index else ""}.json'
                target.parent.mkdir(exist_ok=True)
                target.write_text(redact(source.read_text(errors='replace'), secrets))
                copies.append(shown(target))
        found['files'] = copies
        logged[row.name] = found
    return logged


def redact_file(path, secrets):
    """Redact every secret given from a JSON file of the run's log directory, in place."""
    text = path.read_text(errors='replace')
    redacted = redact(text, secrets)
    if redacted != text:
        path.write_text(redacted)


def write_evidence(run, manifest, image, rows, logs, secrets=()):
    """Write evidence.json of the run to its log directory and return its path; the stack password and every secret
    given (the OIDC fixture's credentials) are redacted from it, from the evidence files copied beside it and from
    the fixture's oidc-private-evidence.json."""
    secrets = (smoke.PASSWORD, *secrets)
    document = evidence_document(run, manifest, image, rows, collect(rows, logs, secrets), identities(image, manifest),
                                 secrets=secrets)
    fixture = logs / 'oidc-private-evidence.json'
    if fixture.is_file():
        redact_file(fixture, secrets)
        document['oidcFixtureEvidence'] = shown(fixture)
    document['finished'] = utc_now()
    path = logs / 'evidence.json'
    path.write_text(json.dumps(document, indent=2) + '\n')
    return path


def http_json(url, payload=None, headers=None):
    request = urllib.request.Request(url, data=None if payload is None else json.dumps(payload).encode(),
                                     headers={'Content-Type': 'application/json', **(headers or {})})
    with urllib.request.urlopen(request, timeout=wait_limit.request()) as response:
        return json.loads(response.read())


# The manifest media types a tag can resolve to; the registry answers with the digest of the one it stores.
MANIFEST_TYPES = ', '.join((
    'application/vnd.oci.image.index.v1+json', 'application/vnd.docker.distribution.manifest.list.v2+json',
    'application/vnd.oci.image.manifest.v1+json', 'application/vnd.docker.distribution.manifest.v2+json'))
DOCKER_HUB_TOKEN = 'https://auth.docker.io/token'
DOCKER_HUB = 'https://registry-1.docker.io'


def registry_digest(image, urlopen=urllib.request.urlopen):
    """The digest a Docker Hub tag (<repository>:<tag>) resolves to, or None when the registry has no such tag.
    Anonymous and read-only: a pull token, then a HEAD request for the tag's manifest."""
    repository, _, tag = image.rpartition(':')
    if '/' not in repository:
        repository = f'library/{repository}'
    query = urllib.parse.urlencode({'service': 'registry.docker.io', 'scope': f'repository:{repository}:pull'})
    with urlopen(f'{DOCKER_HUB_TOKEN}?{query}', timeout=wait_limit.request(30)) as response:
        token = json.loads(response.read())['token']
    request = urllib.request.Request(f'{DOCKER_HUB}/v2/{repository}/manifests/{tag}', method='HEAD',
                                     headers={'Authorization': f'Bearer {token}', 'Accept': MANIFEST_TYPES})
    try:
        with urlopen(request, timeout=wait_limit.request(30)) as response:
            return response.headers['Docker-Content-Digest']
    except urllib.error.HTTPError as exc:
        if exc.code == 404:
            return None
        raise


def floating_tags(image, floating, digest_of):
    """The floating-tags row: every floating tag must resolve to the digest of the exact image. digest_of(tag)
    returns a tag's digest from the registry, or None when the tag is missing."""
    started = time.monotonic()
    try:
        exact = digest_of(image)
        if exact is None:
            problems = [f'{image} is not in the registry']
        else:
            problems = []
            for tag in floating:
                digest = digest_of(tag)
                if digest is None:
                    problems.append(f'{tag} is not in the registry')
                elif digest != exact:
                    problems.append(f'{tag} is {digest}, not {exact} of {image}')
        outcome = (Outcome('FAIL', '; '.join(problems)) if problems else
                   Outcome('PASS', f'{", ".join(floating)} = {image} ({exact})'))
    except Exception as exc:
        outcome = crashed(exc)
    return Row('floating-tags', outcome, time.monotonic() - started)


class Stack:
    """The checked-in stack as one Compose project of this run. Nothing starts before start()."""

    def __init__(self, run, image, metrics, logs, oidc=False, factor=1):
        self.oidc = oidc
        self.factor = factor
        self.fixture = None
        self.secrets = []  # the fixture's credentials, kept for redaction after its private state is erased
        self.fixture_directory = logs / "oidc-private"
        self.image = image
        self.project = project_name(run)
        self.metrics = metrics
        self.ports = None  # known once the stack is up
        self.log = logs / 'stack.log'
        self.environment = stack_environment(image, smoke.PASSWORD, host_ports.pick(), metrics)
        self.context = Context(image=image, password=smoke.PASSWORD, project=self.project)
        self.graphite_url = None

    def command(self, *arguments):
        command = compose_command(self.project, self.metrics)
        if self.oidc:
            command += ['--profile', 'oidc']
        return [*command, *arguments]

    def compose(self, *arguments, timeout):
        return run_logged(self.command(*arguments), self.log, timeout, self.environment)

    def services(self):
        """The gate's own services; the fixture's (oidc profile) are its own to start and remove."""
        return ['dozerdb', *(['prometheus', 'graphite'] if self.metrics else [])]

    def up(self):
        """Start the stack; PortInUse when the Bolt port was taken, with the gate's services removed again."""
        offset = self.log.stat().st_size if self.log.exists() else 0
        # Pulls the pinned images when missing, hence the long limit.
        if self.compose('up', '--detach', '--quiet-pull', timeout=math.ceil(900 * self.factor)) == 0:
            return
        with self.log.open('rb') as log:
            log.seek(offset)
            output = log.read().decode(errors='replace')
        if host_ports.in_use(output):
            self.compose('rm', '--force', '--stop', '--volumes', *self.services(), timeout=wait_limit.seconds(180))
            raise host_ports.PortInUse(f'Bolt port {self.environment["DOZERDB_BOLT_PORT"]}')
        raise NotReady(f'docker compose up failed (see {self.log.name})')

    def repick(self):
        self.environment['DOZERDB_BOLT_PORT'] = str(host_ports.pick())

    def published(self, service, port):
        result = subprocess.run(self.command('port', service, str(port)), cwd=ROOT, capture_output=True, text=True,
                                env={**os.environ, **self.environment})
        if result.returncode:
            raise NotReady(f'docker compose port {service} {port}: {result.stderr.strip()}')
        return host_ports.parse_published(result.stdout)

    def read_ports(self):
        """The host ports of the running stack; Docker assigned all but Bolt's."""
        self.ports = Ports(http=self.published('dozerdb', 7474), bolt=int(self.environment['DOZERDB_BOLT_PORT']),
                           prometheus=self.published('prometheus', 9090) if self.metrics else None,
                           graphite=self.published('graphite', 80) if self.metrics else None)
        self.context = replace(self.context, origin=f'http://127.0.0.1:{self.ports.http}',
                               prometheus_url=f'http://127.0.0.1:{self.ports.prometheus}' if self.metrics else None)
        self.graphite_url = f'http://127.0.0.1:{self.ports.graphite}' if self.metrics else None

    def start(self):
        print(f'RUN  stack: Compose project {self.project} > {shown(self.log)}', flush=True)
        started = time.monotonic()
        try:
            if self.oidc:
                from oidc_fixture import Fixture
                self.fixture = Fixture.create(self.fixture_directory, self.image, self.project)
                self.secrets = fixture_secrets(self.fixture.config)
                self.environment.update(self.fixture.environment())
                self.context = replace(self.context, fixture_state=str(self.fixture_directory))
                # Fixture readiness includes native policy and independently issued tokens.
                print(self.fixture.start(), end='', flush=True)
                # The fixture moves to other host ports when one of its own was taken before its first start.
                self.environment.update(self.fixture.environment())
            try:
                host_ports.retry(self.up, self.repick)
            except host_ports.PortInUse as exc:
                raise NotReady(f'docker compose up: a host port was taken on each of {host_ports.ATTEMPTS} starts: '
                               f'{exc}') from None
            self.read_ports()
            wait_until(self.dozerdb_answers, wait_limit.seconds(180), 'DozerDB')
            rows = [Row('stack', Outcome('PASS'), time.monotonic() - started, self.log)]
        except NotReady as exc:
            rows = [Row('stack', Outcome('FAIL', str(exc)), time.monotonic() - started, self.log)]
        if self.metrics:
            if rows[0].outcome.status != 'PASS':
                rows.append(Row('stack-metrics', Outcome('FAIL', NOT_RUN)))
            else:
                started = time.monotonic()
                try:
                    wait_until(self.prometheus_scrapes, wait_limit.seconds(120), 'Prometheus', interval=2)
                    wait_until(self.graphite_stores, wait_limit.seconds(180), 'Graphite', interval=2)
                    rows.append(Row('stack-metrics', Outcome('PASS'), time.monotonic() - started, self.log))
                except NotReady as exc:
                    rows.append(Row('stack-metrics', Outcome('FAIL', str(exc)), time.monotonic() - started, self.log))
        for row in rows:
            announce(row)
        return rows

    def dozerdb_answers(self):
        answer = http_json(f'{self.context.origin}/db/neo4j/tx/commit', {'statements': [{'statement': 'RETURN 1'}]},
                           {'Authorization': smoke.AUTH})
        assert not answer['errors'], answer['errors']

    def prometheus_scrapes(self):
        url = self.context.prometheus_url
        problem = prometheus_problem(http_json(f'{url}/api/v1/targets'),
                                     http_json(f'{url}/api/v1/query?query={PROMETHEUS_HEAP}'))
        assert problem is None, problem

    def graphite_stores(self):
        query = urllib.parse.urlencode({'query': f'{GRAPHITE_PREFIX}.*'})
        problem = graphite_problem(http_json(f'{self.graphite_url}/metrics/find?{query}'))
        assert problem is None, problem

    def endpoints(self):
        endpoints = {'Browser': f'{self.context.origin}/browser/ (user neo4j, password {self.context.password})',
                     'Bolt': f'bolt://127.0.0.1:{self.environment["DOZERDB_BOLT_PORT"]}'}
        if self.metrics:
            endpoints.update({'Prometheus': self.context.prometheus_url, 'Graphite': self.graphite_url})
        return [f'{name:<11}{where}' for name, where in endpoints.items()]

    def close(self):
        """Record the containers' logs, remove the project with its volumes, and return what remains of it.
        A further Ctrl-C or SIGTERM cannot interrupt the removal."""
        if self.oidc and not self.fixture and (self.fixture_directory / 'private.json').exists():
            from oidc_fixture import Fixture
            self.fixture = Fixture(self.fixture_directory, allow_changed=True)
            self.environment.update(self.fixture.environment())
        if self.fixture:
            self.secrets = fixture_secrets(self.fixture.config)
            # A lane stopped at its time limit can leave its runner container; down would not remove it.
            self.fixture.remove_one_off_containers()
        previous = {number: signal.signal(number, signal.SIG_IGN) for number in (signal.SIGINT, signal.SIGTERM)}
        try:
            with self.log.open('a') as out:
                out.write('\n# container logs\n')
            services = ['dozerdb', *(['prometheus', 'graphite'] if self.metrics else [])]
            self.compose('logs', '--no-color', '--timestamps', *services, timeout=wait_limit.seconds(120))
            self.compose(*DOWN, timeout=wait_limit.seconds(180))
        finally:
            for number, handler in previous.items():
                signal.signal(number, handler)
        left = leftovers(self.project, lambda command: subprocess.run(command, capture_output=True,
                                                                      text=True).stdout.split())
        if self.fixture and not left:
            self.fixture.close()
        announce(Row(f'teardown of {self.project}', Outcome('FAIL', 'left ' + '; '.join(left)) if left
                      else Outcome('PASS', 'no container, volume or network left')))
        return left


def hold(rows, stack):
    print(report(rows), flush=True)
    print(f'HOLD the stack {stack.project} stays up until Ctrl-C:', flush=True)
    for line in stack.endpoints():
        print(f'  {line}', flush=True)
    try:
        signal.pause()
    except KeyboardInterrupt:
        print('Removing the stack', flush=True)


def interrupt(*_):
    raise KeyboardInterrupt


def parse_arguments(argv):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter,
                                     epilog='checks, in the order the gate runs them:\n' + release_checks.listing())
    image = parser.add_mutually_exclusive_group()
    image.add_argument('--image', help="the DozerDB image under test; by default the local build DOZERDB_LOCAL_IMAGE "
                                       "names, else the manifest's local_image")
    image.add_argument('--published', action='store_true',
                       help="test the manifest's image, the published image of the version, after the push")
    parser.add_argument('--manifest', type=Path, default=MANIFEST, help='the line manifest (default: %(default)s)')
    parser.add_argument('--hold', action='store_true', help='leave the stack running after the checks until Ctrl-C')
    parser.add_argument('--time-factor', type=factor_argument, metavar='FACTOR',
                        help='multiply every row\'s time limit by FACTOR for a loaded or slower host (default: '
                             f'{release_checks.TIME_FACTOR_VARIABLE}, else 1)')
    return parser.parse_args(argv)


def factor_argument(text):
    try:
        return release_checks.parse_factor(text, '--time-factor')
    except ValueError as exc:
        raise argparse.ArgumentTypeError(str(exc)) from None


def chosen_factor(args, environ=os.environ):
    """The time factor of the run: --time-factor, else the environment's, else 1."""
    return args.time_factor if args.time_factor is not None else release_checks.time_factor(environ)


def scaled_environment(environ, factor):
    """What the gate adds to its environment, which its checks inherit: the factor, and, unless set by hand, the
    wait limit scaled by it."""
    added = {release_checks.TIME_FACTOR_VARIABLE: f'{factor:g}'}
    if factor != 1 and wait_limit.VARIABLE not in environ:
        added[wait_limit.VARIABLE] = str(math.ceil(wait_limit.DEFAULT * factor - 1e-9))
    return added


def release_name(manifest):
    """The release under test as the server's startup banner names it (the smoke check's banner): DozerDB
    <dozerdb_version> (Neo4j <neo4j_tag>)."""
    return smoke.banner(manifest.distribution_version)


def header(run, manifest, image, logs):
    """The gate's first line: run id, the release under test, its line, the image and where the logs go."""
    return f'Release gate {run}: {release_name(manifest)}, {manifest.line} line, image {image}, logs in {shown(logs)}'


def image_under_test(manifest, args, environ=os.environ):
    """The line's latest local build, or the local build the environment names (DOZERDB_LOCAL_IMAGE), unless
    --published or --image names another image."""
    return args.image or (manifest.image if args.published else
                          environ.get(LOCAL_IMAGE_VARIABLE) or manifest.local_image)


def image_note(manifest, args, environ=os.environ):
    """A NOTE line when the environment, not the manifest or the command line, chose the image: a shell that still
    has the variable set gates that tag, possibly an old build, while a release hand-off gate must test the
    manifest's local_image (the variable unset)."""
    if args.image or args.published or not environ.get(LOCAL_IMAGE_VARIABLE):
        return None
    return (f'NOTE image {environ[LOCAL_IMAGE_VARIABLE]} is the one {LOCAL_IMAGE_VARIABLE} names, not the '
            f"manifest's local_image {manifest.local_image}; a release hand-off gate runs with the variable unset")


def main(argv=None):
    args = parse_arguments(argv)
    signal.signal(signal.SIGTERM, interrupt)  # SIGTERM stops the run the way Ctrl-C does, stack removed
    try:
        manifest = checked_manifest(args.manifest)
    except ManifestError as exc:
        for problem in exc.problems:
            print(f'FAIL manifest {problem}', flush=True)
        print('RESULT FAIL (manifest)', flush=True)
        return 1
    image = image_under_test(manifest, args)
    try:
        factor = chosen_factor(args)
        os.environ.update(scaled_environment(os.environ, factor))
        waits = wait_limit.seconds()
    except ValueError as exc:
        print(f'FAIL time limits: {exc}', flush=True)
        print('RESULT FAIL (time limits)', flush=True)
        return 1
    run = run_id(time.time(), uuid.uuid4().hex[:6])
    logs = LOGS / run
    logs.mkdir(parents=True)
    print(header(run, manifest, image, logs), flush=True)
    note = image_note(manifest, args)
    if note:
        print(note, flush=True)
    print(f'Time limits: each row\'s base limit x {factor:g} ({release_checks.TIME_FACTOR_VARIABLE} or --time-factor); '
          f'wait limit {waits:g} s ({wait_limit.VARIABLE}); {quiet_note(factor, waits)}', flush=True)
    print('Security acceptance: ' + ('required; a security row switched off or skipping a probe fails the run'
                                     if manifest.security_acceptance else 'not required on this line'), flush=True)
    rows = []
    stacks = []  # the stack the run opened, if any, whose fixture credentials the evidence must not contain
    if args.published:
        rows.append(floating_tags(manifest.image, manifest.floating_images, registry_digest))
        announce(rows[0])

    def open_stack(metrics):
        stacks.append(Stack(run, image, metrics, logs, oidc=release_checks.needs_fixture(manifest.checks),
                            factor=factor))
        return stacks[-1]

    def stack_secrets():
        return [secret for stack in stacks for secret in stack.secrets]

    rows += run_all(manifest, image, lambda check, context: execute(check, context, logs, factor, stack_secrets, waits),
                    open_stack, hold=hold if args.hold else None)
    try:
        print(f'EVIDENCE {shown(write_evidence(run, manifest, image, rows, logs, stack_secrets()))}', flush=True)
    except Exception as exc:  # evidence the run cannot export fails it
        with (logs / 'evidence.log').open('a') as out:
            traceback.print_exc(file=out)
        rows.append(Row('evidence', crashed(exc), log=logs / 'evidence.log'))
        announce(rows[-1])
    table = report(rows)
    (logs / 'report.txt').write_text(table + '\n')
    print(table, flush=True)
    return 1 if failed(rows) else 0


if __name__ == '__main__':
    sys.exit(main())
