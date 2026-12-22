# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The release checks the gate runs, in its order: their one definition, and how a finished check's output is
judged (outcome).

scripts/release-gate.py runs CHECKS in this order and lists them in its --help; the line manifest
(release-line.toml, read by scripts/release_line.py) switches each of them on or off by name and knows no
other. A new release check is one entry here and its switch in every line's manifest (plus a service in
scripts/stack/compose.yaml when it needs one).

The security rows (security=True) are the enterprise-security acceptance checks. On a line whose manifest sets
security_acceptance = true, a security row switched off fails the run instead of being skipped, and a security row
that prints a SKIP line for any of its probes fails even when it ends with RESULT PASS. The fixture rows
(fixture=True) run against the stack's isolated OIDC fixture (Keycloak and a TLS DozerDB, scripts/oidc_fixture.py),
which the stack starts when any of them is on and removes with the stack.

Each check's timeout is its base time limit, a liveness bound and never a product check: a row still running at
its limit is stopped and fails, saying how far it got. The release gate multiplies every base limit by one time
factor (--time-factor, or the environment variable DOZERDB_GATE_TIME_FACTOR; default 1) for a loaded or slower
host. A base limit holds the row's measured durations (MEASURED) with a clear margin: at least six times its median
and twice its longest passing run, rounded up to whole 300 s and never below the limit the row had before.

A row is also stopped when its output has been quiet for its quiet limit (quiet_limit): a hung check is found
after about 15 minutes instead of at its time limit, which stays as the backstop. Like the time limit it is a
liveness bound and never a product check.
"""
from dataclasses import dataclass
import math
import re
import sys

import wait_limit


@dataclass(frozen=True)
class Outcome:
    """PASS, FAIL or SKIP, with what a reader of the table needs to know beyond it."""
    status: str
    detail: str = ''


RESULT_LINE = re.compile(r'^RESULT (PASS|FAIL)\b.*$')
# A probe a check reports as skipped: SKIP <form> <probe>: <reason>, or a flow's SKIP <assertion>.
SKIP_LINE = re.compile(r'^SKIP\s+(.*?)(?::\s.*)?$')


def skipped_probes(lines):
    return [SKIP_LINE.match(line).group(1) for line in lines if SKIP_LINE.match(line)]


def outcome(output, exit_status, result_line, security=False):
    """The outcome of a finished check from its output and exit status. A check with result_line prints
    `RESULT PASS` or `RESULT FAIL ...`; its last such line must agree with the exit status. A security row that
    skipped any probe fails: an enterprise-security acceptance row passes only when every probe ran."""
    lines = [line.strip() for line in output.splitlines() if line.strip()]
    results = [line for line in lines if RESULT_LINE.match(line)]
    last = results[-1] if results else None
    if exit_status != 0:
        if last and last.startswith('RESULT FAIL'):
            return Outcome('FAIL', last)
        return Outcome('FAIL', f'exit status {exit_status}: {lines[-1]}' if lines else
                       f'exit status {exit_status}, no output')
    if result_line and last is None:
        return Outcome('FAIL', 'exit status 0 without a RESULT line')
    if result_line and last.startswith('RESULT FAIL'):
        return Outcome('FAIL', f'{last}, yet exit status 0')
    skips = skipped_probes(lines) if security else []
    if skips:
        counted = ('1 skipped probe counts as a failure' if len(skips) == 1 else
                   f'{len(skips)} skipped probes count as failures')
        return Outcome('FAIL', f'{counted} in a security row: {", ".join(skips)}')
    return Outcome('PASS')


@dataclass(frozen=True)
class Context:
    """What a check's command is built from: the image under test and the Open GDS version it must install (the
    manifest's gds_version), and, for a stack check, the stack's DozerDB (HTTP origin and password) and its
    Prometheus (None when the stack runs without metrics). logs is the log directory of the gate's run, for a
    check that keeps files of its own."""
    image: str = None
    gds_version: str = None
    origin: str = None
    password: str = None
    prometheus_url: str = None
    fixture_state: str = None
    logs: str = None
    project: str = None  # the stack's Compose project, for a stack check


@dataclass(frozen=True)
class Check:
    """A release check the gate runs as its own process: command(context) is the command line, result_line says
    whether the script prints a RESULT line, timeout is its base time limit in seconds (limit() scales it), stack
    whether it runs against the gate's stack, security whether it is an enterprise-security acceptance row and
    fixture whether it runs against the stack's OIDC fixture (context.fixture_state). without_prometheus says what a
    flow leaves unchecked when the stack runs without metrics; its passing row then says so. quiet is the row's own
    base quiet limit in seconds, for a script that makes a longer silent wait of its own than the one rule allows
    (quiet_limit())."""
    name: str
    summary: str
    command: object
    result_line: bool
    timeout: int
    stack: bool = False
    without_prometheus: str = None
    security: bool = False
    fixture: bool = False
    quiet: int = None


@dataclass(frozen=True)
class Readiness:
    """A readiness check of the stack itself, which the gate judges while it starts the stack, so it has no
    command of its own. Its switch also decides what the stack runs (stack-metrics: Prometheus and Graphite)."""
    name: str
    summary: str
    stack: bool = True
    security: bool = False
    fixture: bool = False


PYTHON = sys.executable


def fixture_lane(name, script, summary, timeout, quiet=None):
    """An OIDC lane: a script that proves one client path against the stack's fixture, named by its state. A lane
    that prints only at its end gets its time limit as its quiet limit (quiet), which then never acts."""
    return Check(name, f'scripts/{script} --state STATE: {summary}',
                 lambda c: [PYTHON, f'scripts/{script}', '--state', c.fixture_state], True, timeout, stack=True,
                 security=True, fixture=True, quiet=quiet)


def prometheus(context):
    """The option that has a flow assert the database metrics lifecycle through the stack's Prometheus, when the
    stack runs one."""
    return ['--prometheus', context.prometheus_url] if context.prometheus_url else []


def flow_logs(context):
    """The option that has the Browser flow keep its screenshots and transcript in the run's log directory rather
    than in the one directory every run of a shared .build would empty and fill."""
    return ['--log-dir', f'{context.logs}/browser-flow'] if context.logs else []


CHECKS = (
    Check('jars', 'scripts/check-jars.py: JAR contents, notices and service files',
          lambda c: [PYTHON, 'scripts/check-jars.py'], False, 300),
    Check('java-runtime', "scripts/java-runtime-check.py --image IMAGE: the image's Java runtime is at least the "
          "manifest's java_minimum",
          lambda c: [PYTHON, 'scripts/java-runtime-check.py', '--image', c.image], True, 300, security=True),
    Check('smoke-plugin', 'scripts/smoke.py plugin: the shaded plugin in stock Neo4j',
          lambda c: [PYTHON, 'scripts/smoke.py', 'plugin'], False, 900),
    Check('smoke-distribution', 'scripts/smoke.py distribution: the standalone archive',
          lambda c: [PYTHON, 'scripts/smoke.py', 'distribution'], False, 900),
    Check('smoke-docker', 'scripts/smoke.py docker --image IMAGE: the image',
          lambda c: [PYTHON, 'scripts/smoke.py', 'docker', '--image', c.image], False, 900),
    Check('metrics', 'scripts/metrics-check.py --image IMAGE: every delivery form with a real Prometheus',
          lambda c: [PYTHON, 'scripts/metrics-check.py', '--image', c.image], True, 1800),
    Check('query-log', 'scripts/query-log-check.py --image IMAGE: the query log on every delivery form, its entries '
          'matched against the field inventory',
          lambda c: [PYTHON, 'scripts/query-log-check.py', '--image', c.image], True, 1800),
    Check('secure-connectors', 'scripts/secure-connectors-check.py: verified TLS, connector refusal and provider trust',
          lambda c: [PYTHON, 'scripts/secure-connectors-check.py', '--image', c.image], True, 3900, security=True),
    Check('recovery', 'scripts/recovery-check.py --image IMAGE: migration, offline backup and restore of policy and '
          'its security log on every delivery form, hardened image permissions and user ID modes',
          lambda c: [PYTHON, 'scripts/recovery-check.py', '--image', c.image], True, 3600, security=True),
    Check('docker-plugins', 'scripts/docker-plugins.py --image IMAGE --gds-version GDS: APOC and Open GDS from '
          'NEO4J_PLUGINS, GDS at the manifest\'s gds_version',
          lambda c: [PYTHON, 'scripts/docker-plugins.py', '--image', c.image, '--gds-version', c.gds_version], True,
          1200),
    Check('plugin-authorization', 'scripts/plugin-authorization-check.py --image IMAGE: installed APOC and Open GDS '
          "keep a limited user's rights, each refusal beside an administrator control",
          lambda c: [PYTHON, 'scripts/plugin-authorization-check.py', '--image', c.image], True, 1200, security=True),
    Check('sso-quickstart', 'scripts/sso-quickstart-check.py --image IMAGE: the published Keycloak demo, signed in to '
          'as each of its users, headless Chromium',
          lambda c: [PYTHON, 'scripts/sso-quickstart-check.py', '--image', c.image], True, 900),
    Check('outgoing-traffic', 'scripts/outgoing-traffic-check.py --image IMAGE: neither the server nor Browser sends '
          'telemetry, and every host the jars name was reviewed',
          lambda c: [PYTHON, 'scripts/outgoing-traffic-check.py', '--image', c.image], True, 900),
    Readiness('stack-metrics', "the stack's Prometheus scrapes DozerDB and its Graphite stores series"),
    # Its script waits up to 900 s for its probe without printing and then reports that itself; with its quiet limit
    # at the row's time limit the script's own report comes first.
    Check('oidc-fixture', 'isolated Keycloak, verified Browser TLS, native and access-token Bolt policy',
          lambda c: [PYTHON, 'scripts/oidc-fixture.py', 'check', '--state', c.fixture_state], True, 1200, stack=True,
          security=True, fixture=True, quiet=1200),
    fixture_lane('oidc-java', 'oidc-java-check.py', 'an independently acquired token over the Java driver', 900),
    fixture_lane('oidc-browser', 'oidc-browser-check.py',
                 'packaged Browser PKCE sign-in, session lifecycle and policy, headless Chromium', 2100, quiet=2100),
    fixture_lane('oidc-http', 'oidc-http-check.py', 'bearer admission over the HTTP API and the Query API', 900),
    fixture_lane('oidc-lifecycle', 'oidc-lifecycle-check.py',
                 'revocation at Keycloak, token expiry and driver renewal, measured', 1500, quiet=1500),
    Check('cypher-flow', "scripts/cypher-flow.py against the stack's DozerDB",
          lambda c: [PYTHON, 'scripts/cypher-flow.py', c.origin, c.password, *prometheus(c)], True, 900, stack=True,
          without_prometheus='metrics lifecycle assertions skipped'),
    Check('browser-flow', "scripts/browser-flow.mjs against the stack's DozerDB, headless Chromium",
          lambda c: ['node', 'scripts/browser-flow.mjs', c.origin, c.password, *prometheus(c), *flow_logs(c)],
          True, 900, stack=True, without_prometheus='metrics lifecycle and :sysinfo assertions skipped'),
)
NAMES = tuple(check.name for check in CHECKS)

# Per row, its median and its longest passing duration in seconds over the 131 gate runs of both lines kept under
# .build/logs/release-gate on 2026-11-19 (calendar and LTS, 2026-10-30 to 2026-11-19, alone and beside builds and
# other gates). secure-connectors' longest is the run stopped at 1200 s with 94 of its 147 checks done, projected
# to all of them (1877 s); recovery's is 1205 s, which passed under the old 1800 s limit. sso-quickstart joined later;
# its numbers are its first passing run, on a macOS arm64 host with the Keycloak image already pulled. outgoing-traffic
# joined after it; its numbers are its first runs of both lines on Linux build nodes, beside a Java test run.
MEASURED = {
    'jars': (0, 1), 'java-runtime': (1, 2), 'smoke-plugin': (65, 259), 'smoke-distribution': (65, 262),
    'smoke-docker': (51, 75),
    'metrics': (77, 367), 'query-log': (65, 176), 'secure-connectors': (352, 1877), 'recovery': (597, 1205),
    'docker-plugins': (22, 72), 'plugin-authorization': (18, 32), 'oidc-fixture': (3, 8), 'oidc-java': (6, 136),
    'oidc-browser': (283, 290), 'oidc-http': (122, 124), 'oidc-lifecycle': (128, 132), 'cypher-flow': (10, 14),
    'browser-flow': (18, 25), 'sso-quickstart': (53, 53), 'outgoing-traffic': (73, 85),
}

TIME_FACTOR_VARIABLE = 'DOZERDB_GATE_TIME_FACTOR'


def parse_factor(text, source):
    """A time factor: a plain decimal number (wait_limit.DECIMAL) of at least 1, since a factor only raises the
    limits the measurements set; ValueError naming source otherwise."""
    value = wait_limit.decimal(text)
    if value is None or value < 1:
        raise ValueError(f'{source} must be a number of at least 1, found {text!r}')
    return int(value) if value.is_integer() else value


def time_factor(environ):
    """The time factor the environment sets (TIME_FACTOR_VARIABLE), 1 when it sets none."""
    text = environ.get(TIME_FACTOR_VARIABLE)
    return 1 if text is None else parse_factor(text, TIME_FACTOR_VARIABLE)


def limit(check, factor):
    """A check's time limit in whole seconds: its base limit times the factor, rounded up."""
    return math.ceil(check.timeout * factor - 1e-9)


# How long a check's output may stay quiet at least before the gate takes it for hung, in seconds.
QUIET_FLOOR = 900
# The longest wait a check makes without printing a line: neo4j-admin in scripts/recovery-check.py
# (wait_limit.seconds(at_least=600)). Every other wait of a check is the wait limit or a request inside one.
LONGEST_INNER_WAIT = 600


# Per row, the longest time its output did not grow, in seconds, as the gate measured it (the row's `quiet` in
# evidence.json, to 2 s): calendar gate 20261120-133921-1e9db3 on a Linux build node (8 vCPU, the gate alone,
# 1-minute load 0.1 to 4.2). The OIDC lanes print everything at the end, so they are quiet for their whole run. A
# quiet limit must hold twice a row's longest measured quiet time; a row that outgrows that gets a base of its own
# (Check.quiet). java-runtime joined the gate after that run: it prints its one line at its end, so its quiet time
# is its duration, the longest of its runs on a Linux build node (MEASURED). sso-quickstart joined later too: it is quiet
# while the demo starts, at most the whole of its run (MEASURED). So is outgoing-traffic, while its servers start and
# are observed.
MEASURED_QUIET = {
    'jars': 1, 'java-runtime': 2, 'smoke-plugin': 48, 'smoke-distribution': 46, 'smoke-docker': 30, 'metrics': 12,
    'query-log': 22, 'secure-connectors': 22, 'recovery': 34, 'docker-plugins': 12, 'plugin-authorization': 12,
    'oidc-fixture': 5, 'oidc-java': 7, 'oidc-browser': 294, 'oidc-http': 121, 'oidc-lifecycle': 132,
    'cypher-flow': 4, 'browser-flow': 6, 'sso-quickstart': 38, 'outgoing-traffic': 40,
}


def quiet_limit(check, factor, wait):
    """A check's quiet limit in whole seconds: the gate stops a row whose output has not grown for this long. It is
    the largest of QUIET_FLOOR, twice the wait limit of the run (wait: a check may wait the whole limit twice in a
    row without printing, a stop and then a start) and LONGEST_INNER_WAIT, or the row's own base (Check.quiet), times
    the factor, rounded up. The row's time limit stays as the backstop: a quiet limit at or above it never acts."""
    base = check.quiet if check.quiet is not None else max(QUIET_FLOOR, 2 * wait, LONGEST_INNER_WAIT)
    return math.ceil(base * factor - 1e-9)


def needs_fixture(checks):
    """Whether the stack must start the OIDC fixture: some fixture row is switched on in checks (name: bool)."""
    return any(checks[check.name] for check in CHECKS if check.fixture)


def listing():
    """The checks in their order with what each runs, as the gate's --help shows them."""
    width = max(map(len, NAMES)) + 2
    return '\n'.join(f'  {check.name:<{width}}{check.summary}' for check in CHECKS)
