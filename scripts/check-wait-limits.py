#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""Refuses a wait bounded by a number of its own in the Maven test sources and in the packaged-check scripts.

Every wait for something that must happen takes its limit from the one shared wait limit: WaitLimit in the test
sources (core/src/test/java/org/dozerdb/test/WaitLimit.java), scripts/wait_limit.py and scripts/wait_limit.mjs in
the check scripts. A wait with a number of its own (a 30-second latch, a 10-second request) is what fails on a loaded
or slower machine, so this check finds one and names the file and the line:

- Java: a timed call with a number (await, get, poll, waitFor ... with a number and a TimeUnit, or a Duration made
  of a number), join(n), wait(n), a socket limit, anything named *timeout* given a number, @Timeout, a deadline or
  timeout variable computed from a number, and a *LIMIT*, *WAIT* or *BOUND* constant made of a number.
- Python: timeout=<number>, time.monotonic() + <number>, a *LIMIT*, *TIMEOUT* or *DEADLINE* constant made of a number,
  settimeout(n), create_connection(address, n), join(n), wait(n).
- JavaScript: a *timeout* or *deadline* property or constant or a *LIMIT* constant given a number, Date.now() +
  <number>, setDefaultTimeout(n), setDefaultNavigationTimeout(n), AbortSignal.timeout(n), setTimeout(n, ...) of a
  socket or request.

A value that is not a wait limit (a timing assertion, a product value under test, a window in which nothing may
happen) stays, with a comment on its line or directly above it that starts `Not a wait limit:` and gives the reason.

usage: python3 scripts/check-wait-limits.py     (exit 1 and one line per finding when there is any)
The scripts suite runs it on the repository (scripts/tests/test_check_wait_limits.py).
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[1]

# The one place of the number in each language.
EXEMPT = ('core/src/test/java/org/dozerdb/test/WaitLimit.java', 'scripts/wait_limit.py', 'scripts/wait_limit.mjs',
          'scripts/stack/oidc-runner/wait_limit.mjs')  # the runner image's copy of scripts/wait_limit.mjs
# The scripts a release gate row runs and the probes and modules they use; the directory of the OIDC runner's
# container-side scripts is checked whole.
SCRIPTS = (
    'smoke.py', 'release-gate.py', 'release_checks.py', 'check-jars.py', 'check-kernel-lifecycle-runtime.py',
    'java-runtime-check.py', 'java_runtime.py',
    'metrics-check.py', 'metrics_lifecycle.py', 'metrics-lifecycle.mjs', 'query-log-check.py',
    'secure-connectors-check.py', 'secure-bolt-probe.mjs', 'recovery-check.py', 'recovery-bolt-probe.mjs',
    'docker-plugins.py', 'plugin-authorization-check.py', 'sso-quickstart-check.py', 'sso-quickstart.mjs',
    'outgoing-traffic-check.py', 'outgoing-traffic.mjs',
    'oidc_fixture.py', 'oidc-fixture.py', 'oidc-java-check.py',
    'oidc-browser-check.py', 'oidc-http-check.py', 'oidc-lifecycle-check.py', 'OidcBoltProbe.java',
    'fixtures/TrustedHttpsProbe.java', 'cypher-flow.py',
    'browser-flow.mjs', 'probes.py', 'host_ports.py', 'tls_fixtures.py',
    'upgrade-check.py', 'upgrade-browser-probe.mjs',  # maintainer-only checks; skipped when absent
)
RUNNER = 'stack/oidc-runner'

REASON = re.compile(r'not a wait limit\s*:\s*\S.{8,}', re.IGNORECASE)
NUMBER = r'\d[\d_]*(?:\.\d+)?[LlFfDd]?'
LITERAL = re.compile(rf'^{NUMBER}$')
DURATION = re.compile(rf'^(?:java\.time\.)?Duration\.of\w*\(\s*{NUMBER}\s*(?:,[^()]*)?\)$')
UNIT = re.compile(r'(?:\bTimeUnit\.\w+|^(?:NANO|MICRO|MILLI)?SECONDS|^MINUTES|^HOURS)$')
# Calls that wait for at most the time they are given.
TIMED = {'await', 'awaitTermination', 'awaitUninterruptibly', 'get', 'poll', 'offer', 'tryAcquire', 'tryLock',
         'waitFor', 'orTimeout', 'completeOnTimeout', 'invokeAll', 'invokeAny', 'exchange'}
# Calls whose one number is a time in milliseconds.
SINGLE = {'join', 'wait', 'setSoTimeout', 'setConnectTimeout', 'setReadTimeout'}
CALL = re.compile(r'(?<![\w$])(@?[A-Za-z_$][\w$]*)\s*\(')
CLOCK_PLUS = re.compile(r'System\s*\.\s*(?:nanoTime|currentTimeMillis)\s*\(\s*\)\s*\+([^;]*)')
VARIABLE = re.compile(r'(?<![\w$.])(\w*(?:deadline|timeout)\w*)\s*=(?!=)([^;]*);', re.IGNORECASE)
# A constant named for a wait whose value is a number, a product of numbers or a Duration made of one.
CONSTANT = re.compile(r'(?<![\w$.])(?:int|long|double|float|(?:java\.time\.)?Duration)\s+'
                      r'((?:[A-Z0-9]+_)*(?:LIMIT|WAIT|BOUND)(?:_[A-Z0-9]+)*)\s*=(?!=)([^;]*);')
NUMBERS = re.compile(rf'^{NUMBER}(?:\s*[*+]\s*{NUMBER})*$')
HAS_NUMBER = re.compile(r'(?<![\w$.])\d')

JAVA_HINT = 'use WaitLimit (SECONDS, MILLIS, until), or say why in a comment: "Not a wait limit: <reason>"'
PYTHON_HINT = 'use wait_limit (seconds, request, until), or say why in a comment: "Not a wait limit: <reason>"'
JAVASCRIPT_HINT = ('use wait_limit.mjs (waitLimitSeconds, requestLimitSeconds), or say why in a comment: '
                   '"Not a wait limit: <reason>"')


def exempt(path):
    return pathlib.PurePosixPath(path).as_posix() in EXEMPT


def blanked(text, line_comment, block=None, quotes=('"', "'"), triple=()):
    """The text with every comment and string literal replaced by spaces (line breaks kept, so offsets and line
    numbers hold), and the comments' text per line number."""
    code, comments, i, line = [], {}, 0, 1
    size = len(text)

    def keep(piece):
        nonlocal line
        code.append(piece)
        line += piece.count('\n')

    def blank(piece, comment=False):
        nonlocal line
        for part in piece.split('\n')[:-1]:
            if comment:
                comments[line] = comments.get(line, '') + part
            code.append(' ' * len(part) + '\n')
            line += 1
        last = piece.split('\n')[-1]
        if comment:
            comments[line] = comments.get(line, '') + last
        code.append(' ' * len(last))

    while i < size:
        if text.startswith(line_comment, i):
            end = text.find('\n', i)
            end = size if end < 0 else end
            blank(text[i:end], comment=True)
            i = end
        elif block and text.startswith(block[0], i):
            end = text.find(block[1], i + len(block[0]))
            end = size if end < 0 else end + len(block[1])
            blank(text[i:end], comment=True)
            i = end
        elif any(text.startswith(mark, i) for mark in triple):
            mark = next(mark for mark in triple if text.startswith(mark, i))
            end = text.find(mark, i + len(mark))
            end = size if end < 0 else end + len(mark)
            blank(text[i:end])
            i = end
        elif text[i] in quotes:
            quote, end = text[i], i + 1
            while end < size and text[end] != quote and text[end] != '\n':
                end += 2 if text[end] == '\\' else 1
            end = min(size, end + 1)
            blank(text[i:end])
            i = end
        else:
            keep(text[i])
            i += 1
    return ''.join(code), comments


CONTINUES = (',', '(', '[', '=', '+', '.', '?')
CONTINUED = ('.', '+', '?', ':', ')', ']', '&&', '||')


def first_line(code_lines, line):
    """The line on which the statement that reaches line begins: a line continues the one above when that one ends
    with an opening bracket, a comma or an operator, or when it starts with a closing bracket or an operator itself."""
    for _ in range(12):
        above = code_lines[line - 2].strip() if line >= 2 else ''
        here = code_lines[line - 1].strip()
        if not above or not (above.endswith(CONTINUES) or here.startswith(CONTINUED)):
            break
        line -= 1
    return line


def explained(comments, code_lines, line):
    """Whether the line says why it is not a wait limit: in a comment on it, or in the comment lines directly
    above its statement (lines that hold nothing but a comment)."""
    if REASON.search(comments.get(line, '')):
        return True
    above, text = first_line(code_lines, line) - 1, []
    while above >= 1 and above in comments and not code_lines[above - 1].strip():
        text.insert(0, comments[above])
        above -= 1
    return bool(REASON.search(' '.join(part.strip(' /*#') for part in text)))


def arguments(code, start):
    """The top-level arguments of the call whose opening parenthesis is at start, each stripped; None when the
    parenthesis never closes."""
    depth, piece, found = 0, [], []
    for i in range(start, len(code)):
        ch = code[i]
        if ch in '([{':
            depth += 1
            if depth == 1:
                continue
        elif ch in ')]}':
            depth -= 1
            if depth == 0:
                found.append(''.join(piece).strip())
                return [argument for argument in found if argument]
        elif ch == ',' and depth == 1:
            found.append(''.join(piece).strip())
            piece = []
            continue
        piece.append(ch)
    return None


def numbered(arguments_):
    """Whether a call's arguments hold a time given as a number: a number followed by a time unit, or a Duration
    made of a number."""
    for index, argument in enumerate(arguments_):
        compact = re.sub(r'\s+', ' ', argument)
        if DURATION.match(compact):
            return True
        if LITERAL.match(compact) and index + 1 < len(arguments_) and UNIT.search(arguments_[index + 1].strip()):
            return True
    return False


def java_findings(text):
    """(line, message) for every wait in a Java source that is bounded by a number of its own."""
    code, comments = blanked(text, '//', ('/*', '*/'), triple=('"""',))
    code_lines = code.split('\n')
    found = {}

    def report(offset, what):
        line = code.count('\n', 0, offset) + 1
        if line not in found and not explained(comments, code_lines, line):
            excerpt = re.sub(r'\s+', ' ', text[offset:offset + len(what)]).strip()[:120]
            found[line] = f'{excerpt}: a wait with a number of its own; {JAVA_HINT}'

    for call in CALL.finditer(code):
        name = call.group(1)
        given = arguments(code, call.end() - 1)
        if given is None:
            continue
        what = code[call.start():_closing(code, call.end() - 1) + 1]
        timed = name in TIMED and numbered(given)
        single = name in SINGLE and len(given) == 1 and LITERAL.match(given[0])
        connect = name == 'connect' and len(given) == 2 and LITERAL.match(given[1])
        timeout = 'timeout' in name.lower() and (
            numbered(given) or any(LITERAL.match(argument) or DURATION.match(re.sub(r'\s+', ' ', argument))
                                   for argument in given))
        if timed or single or connect or timeout:
            report(call.start(), what)
    for clock in CLOCK_PLUS.finditer(code):
        if HAS_NUMBER.search(clock.group(1)) and 'WaitLimit' not in clock.group(1):
            report(clock.start(), clock.group(0))
    for variable in VARIABLE.finditer(code):
        if HAS_NUMBER.search(variable.group(2)) and 'WaitLimit' not in variable.group(2):
            report(variable.start(), variable.group(0))
    for constant in CONSTANT.finditer(code):
        value = re.sub(r'\s+', ' ', constant.group(2)).strip()
        if NUMBERS.match(value) or DURATION.match(value):
            report(constant.start(), constant.group(0))
    return sorted(found.items())


def _closing(code, start):
    """The offset of the parenthesis that closes the one at start (the end of the text when none does)."""
    depth = 0
    for i in range(start, len(code)):
        if code[i] == '(':
            depth += 1
        elif code[i] == ')':
            depth -= 1
            if depth == 0:
                return i
    return len(code) - 1


def pattern_findings(text, code, comments, patterns, hint):
    code_lines = code.split('\n')
    found = {}
    for pattern in patterns:
        for match in pattern.finditer(code):
            line = code.count('\n', 0, match.start()) + 1
            if line not in found and not explained(comments, code_lines, line):
                excerpt = re.sub(r'\s+', ' ', text[match.start():match.end()]).strip()[:120]
                found[line] = f'{excerpt}: a wait with a number of its own; {hint}'
    return sorted(found.items())


# A number, or a product or sum of numbers (15 * 60), that is the whole value: not the factor of a product with
# something else (2 * wait_limit.seconds()).
VALUE = rf'{NUMBER}(?:\s*[*+]\s*{NUMBER})*'
# What follows on the next line belongs to it only when it continues the product.
ALONE = r'(?![\w.(]|\s*[*/])'
LIMIT = r'\b(?:[A-Z0-9]+_)*LIMIT(?:_[A-Z0-9]+)*'
PYTHON = (re.compile(rf'\b\w*(?:timeout|deadline)\w*\s*=\s*{VALUE}{ALONE}', re.IGNORECASE),
          re.compile(rf'{LIMIT}\s*=\s*{VALUE}{ALONE}'),
          re.compile(rf'time\s*\.\s*(?:monotonic|time)\s*\(\s*\)\s*\+\s*{VALUE}{ALONE}'),
          re.compile(rf'\.\s*(?:settimeout|join|wait)\s*\(\s*{VALUE}\s*\)'),
          # The second argument; the address before it holds at most one level of parentheses.
          re.compile(rf'\bcreate_connection\s*\(\s*(?:\((?:[^()]|\([^()]*\))*\)|[\w.]+)\s*,\s*{VALUE}\s*[,)]'))
JAVASCRIPT = (re.compile(rf'\b\w*(?:timeout|deadline)\w*\s*[:=]\s*{VALUE}{ALONE}', re.IGNORECASE),
              re.compile(rf'{LIMIT}\s*=\s*{VALUE}{ALONE}'),
              re.compile(rf'Date\s*\.\s*now\s*\(\s*\)\s*\+\s*{VALUE}{ALONE}'),
              re.compile(rf'\bsetDefault(?:Navigation)?Timeout\s*\(\s*{VALUE}\s*\)'),
              re.compile(rf'\bAbortSignal\s*\.\s*timeout\s*\(\s*{VALUE}\s*\)'),
              re.compile(rf'\.\s*setTimeout\s*\(\s*{VALUE}\s*[,)]'))


def python_findings(text):
    """(line, message) for every timeout=<number> and clock + <number> in a Python script."""
    code, comments = blanked(text, '#', triple=('"""', "'''"))
    return pattern_findings(text, code, comments, PYTHON, PYTHON_HINT)


def javascript_findings(text):
    """(line, message) for every *timeout* given a number and Date.now() + <number> in a JavaScript module."""
    code, comments = blanked(text, '//', ('/*', '*/'), quotes=('"', "'", '`'))
    return pattern_findings(text, code, comments, JAVASCRIPT, JAVASCRIPT_HINT)


def java_test_files(root):
    """Every Java test source of every module (a directory of the root with src/test/java)."""
    return sorted(path for tests in sorted(root.glob('*/src/test/java')) for path in tests.rglob('*.java')
                  if not exempt(path.relative_to(root)))


def script_files(root):
    """The packaged-check scripts: SCRIPTS and the OIDC runner's directory."""
    scripts = root / 'scripts'
    named = [scripts / name for name in SCRIPTS if (scripts / name).is_file()]
    runner = sorted((scripts / RUNNER).glob('*.mjs')) if (scripts / RUNNER).is_dir() else []
    return sorted(path for path in [*named, *runner] if not exempt(path.relative_to(root)))


def findings(root=ROOT):
    """One 'path:line: message' per wait bounded by a number of its own, in the test sources and the scripts."""
    by_suffix = {'.java': java_findings, '.py': python_findings, '.mjs': javascript_findings}
    lines = []
    for path in [*java_test_files(root), *script_files(root)]:
        for line, message in by_suffix[path.suffix](path.read_text()):
            lines.append(f'{path.relative_to(root).as_posix()}:{line}: {message}')
    return lines


def main():
    found = findings()
    for line in found:
        print(line)
    if found:
        print(f'{len(found)} waits with a number of their own', file=sys.stderr)
    return 1 if found else 0


if __name__ == '__main__':
    sys.exit(main())
