# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The one wait limit of the packaged checks: how long a check waits for something that must happen (a server
answering, a container exiting, a log line, a file) before it reports that it did not.

A polling wait returns as soon as its condition holds, so the limit costs a passing run nothing; on a loaded or
slower host it is what keeps a slow start from failing a check. The default is 120 s, as for the Maven tests'
WaitLimit; the environment variable DOZERDB_WAIT_LIMIT_SECONDS raises it for one run (the release gate sets it
from its --time-factor when it is unset); it is a plain decimal number of seconds and never below the default, so
no wait is shorter than the value it had before (every wait had at most 120 s, every request at most 60 s, or keeps
its own value as a minimum, at_least). One request or handshake inside such a wait gets half the limit
(request()), so a wait has room for a second attempt. The JavaScript probes read the same variable through
scripts/wait_limit.mjs.

Not for a timing assertion (something that must happen within a given time) or a product value under test (a
read deadline, a token lifetime, a window in which nothing may happen): those keep their own value and a comment
saying why.
"""
import os
import re
import time

VARIABLE = 'DOZERDB_WAIT_LIMIT_SECONDS'
DEFAULT = 120


# A plain decimal number, as scripts/wait_limit.mjs accepts it too: digits with an optional fraction, no sign,
# exponent, underscore or other base.
DECIMAL = re.compile(r'\s*\d+(?:\.\d+)?\s*')


def decimal(text):
    """The value of a plain decimal number (DECIMAL), or None for any other text."""
    return float(text) if isinstance(text, str) and DECIMAL.fullmatch(text) else None


class LimitError(ValueError):
    """The variable holds something other than a number of seconds of at least the default."""


class NotReady(Exception):
    """A wait reached its limit without the answer it waited for."""


def seconds(at_least=0, environ=None):
    """The limit of a polling wait, or of a whole probe process: the variable's value (default 120 s, and never
    set below it), and never less than at_least."""
    environ = os.environ if environ is None else environ
    text = environ.get(VARIABLE)
    if text is None:
        value = DEFAULT
    else:
        value = decimal(text)
        if value is None or value < DEFAULT:
            raise LimitError(f'{VARIABLE} must be a number of seconds of at least {DEFAULT}, found {text!r}')
        value = int(value) if value.is_integer() else value
    return max(value, at_least)


def request(at_least=0, environ=None):
    """The limit of one request, connection or handshake made inside a wait: half the wait limit (60 s by default),
    and never less than at_least."""
    half = seconds(environ=environ) / 2
    return max(int(half) if float(half).is_integer() else half, at_least)


def deadline(at_least=0, clock=None, environ=None):
    """The clock reading (time.monotonic by default) at which a wait that starts now reaches its limit."""
    return (clock or time.monotonic)() + seconds(at_least, environ)


def until(probe, what, at_least=0, interval=1.0, errors=(Exception,), clock=None, sleep=None, environ=None):
    """Call probe until it returns instead of raising one of errors, sleeping interval between calls and never past
    the limit; return its value, or raise NotReady naming what was awaited, the limit and the probe's last error.
    Any other error ends the wait at once. clock and sleep default to time.monotonic and time.sleep."""
    clock, sleep = clock or time.monotonic, sleep or time.sleep
    limit = seconds(at_least, environ)
    end = clock() + limit
    while True:
        try:
            return probe()
        except errors as exc:
            last = exc
        remaining = end - clock()
        if remaining <= 0:
            raise NotReady(f'{what} not ready after {limit:g} s: {str(last).strip() or type(last).__name__}')
        sleep(min(interval, remaining))
