# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""Host ports of the packaged checks, all on 127.0.0.1, safe beside any other process on the machine.

A port nothing has to know before the start is one Docker assigns (publish(container port)) and the check reads
back (published()). A port written into a server's configuration before it starts (an advertised address, a
redirect URI) is picked free (pick()); another process can take it before the server binds it, so such a start
goes through retry(), which picks again after a start that failed on a taken port. A port a check expects to find
closed is reserved while the server starts: held bound and not listening, so nothing else opens it meanwhile, and a
server that tries to listen there fails its start (expect_closed()); the check releases it just before it probes
the port, so that a listener the server opened on any address answers the probe."""
import re
import socket
import subprocess
import sys
import time

# Starts of one server, the first included, before a taken host port fails the check.
ATTEMPTS = 5
# A start that failed because a host port was taken, as Docker, Docker Desktop, Neo4j and the JVM report it.
IN_USE = re.compile(r'\b(address|port)\b[^\n]*\balready (in use|allocated)|\bports are not available\b',
                    re.IGNORECASE)


class PortInUse(Exception):
    """A start failed because a host port it needed was taken. What the start created is removed already. lines:
    every line of the start's output that reports a taken port."""

    def __init__(self, message, lines=()):
        super().__init__(message)
        self.lines = list(lines) or [message]


class ClosedPortUsed(AssertionError):
    """A server tried to listen on a port its check expects it to leave closed: a verdict, never retried."""


class NotRunning(RuntimeError):
    """A container that published() asked about is not running (it exited, or no longer exists)."""


def in_use(text):
    """Whether a start's output reports a taken host port."""
    return bool(IN_USE.search(text or ''))


def taken(text):
    """The PortInUse of a start whose output text reports a taken host port: the first line that says so is its
    message."""
    lines = [line for line in text.splitlines() if in_use(line)]
    return PortInUse(lines[0], lines)


def expect_closed(error, ports):
    """Raise ClosedPortUsed when the taken port of a PortInUse is one of ports, which the check reserved because
    nothing may listen on them: the server tried to listen there, so another start would not help."""
    for port in ports:
        for line in error.lines:
            if re.search(rf':{port}(?!\d)', line):
                raise ClosedPortUsed(f'the server tried to listen on a port expected closed, 127.0.0.1:{port}: '
                                     f'{line.strip()}') from error


def pick(count=1):
    """count distinct ports free on 127.0.0.1 at this moment (one int for count=1), for a server that must know
    its port before it starts. They are released again: start the server through retry()."""
    sockets = []
    try:
        for _ in range(count):
            sockets.append(socket.socket())
            sockets[-1].bind(('127.0.0.1', 0))
        ports = [sock.getsockname()[1] for sock in sockets]
    finally:
        for sock in sockets:
            sock.close()
    return ports[0] if count == 1 else ports


class Reservation:
    """A port of 127.0.0.1 held bound and not listening until close(): a connection to it is refused, and no other
    process can listen on it meanwhile. For a port a check asserts nothing listens on."""

    def __init__(self):
        self.socket = socket.socket()
        self.socket.bind(('127.0.0.1', 0))
        self.port = self.socket.getsockname()[1]

    def close(self):
        """Release the port (again: a no-op)."""
        self.socket.close()


def publish(container_port, host_port=None):
    """The docker run arguments that publish a container port on 127.0.0.1: on host_port, or, without one, on a
    port Docker assigns (read it back with published())."""
    return ['--publish', f'127.0.0.1:{host_port or ""}:{container_port}']


def parse_published(output):
    """The 127.0.0.1 host port in the output of docker port or docker compose port."""
    for line in output.split():
        host, _, port = line.rpartition(':')
        if host == '127.0.0.1' and port.isdigit():
            return int(port)
    raise RuntimeError(f'no host port on 127.0.0.1 in {output!r}')


def running(container, run=None):
    """Whether the named container exists and is running."""
    result = (run or subprocess.run)(['docker', 'inspect', '--format', '{{.State.Running}}', container],
                                     capture_output=True, text=True)
    return result.returncode == 0 and result.stdout.strip() == 'true'


def published(container, container_port, run=None, seconds=30, clock=time.monotonic, sleep=time.sleep):
    """The host port on 127.0.0.1 that a container port of a running container is published on. Right after a
    restart Docker can list the port before its new binding: asked again until it shows, for at most seconds,
    while the container runs. NotRunning at once for a container that is not running: it publishes nothing."""
    run = run or subprocess.run
    deadline = clock() + seconds
    while True:
        result = run(['docker', 'port', container, f'{container_port}/tcp'], capture_output=True, text=True)
        if result.returncode == 0:
            return parse_published(result.stdout)
        if not running(container, run):
            raise NotRunning(f'container {container} is not running: {result.stderr.strip()}')
        if clock() >= deadline:
            raise RuntimeError(f'docker port {container} {container_port}: {result.stderr.strip()}')
        sleep(0.25)


def remove_container(container, run=None):
    """Remove a named container whatever its state (created by a run that failed, running or exited) with its
    anonymous volumes; a named volume stays. Nothing happens when no such container exists."""
    run = run or subprocess.run
    run(['docker', 'rm', '--force', '--volumes', container], check=True, stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL)


def docker_run(command, container, run=None, **kwargs):
    """Run a docker run (or start) of the named container, its errors shown as they come. When it fails, the
    container it may have created is removed (remove_container), then PortInUse is raised for a taken host port
    and CalledProcessError otherwise."""
    run = run or subprocess.run
    result = run([str(part) for part in command], stderr=subprocess.PIPE, text=True, **kwargs)
    if result.stderr:
        sys.stderr.write(result.stderr)
        sys.stderr.flush()
    if result.returncode:
        remove_container(container, run)
        if in_use(result.stderr):
            raise taken(result.stderr)
        raise subprocess.CalledProcessError(result.returncode, command, result.stdout, result.stderr)
    return result


def retry(start, repick, attempts=ATTEMPTS, say=print):
    """Call start() until it returns; after a start that raised PortInUse, call repick() to choose new ports and
    start again, at most attempts starts in all. The last PortInUse propagates; any other error at once."""
    for attempt in range(1, attempts + 1):
        try:
            return start()
        except PortInUse as error:
            if attempt == attempts:
                raise
            say(f'RETRY host port taken ({error}); start {attempt + 1} of {attempts} on new ports', flush=True)
            repick()
