# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""Where a checkout keeps build state that is its own.

.build may be one directory shared by several checkouts of the repository (linked worktrees point at it with a
symbolic link, so the Maven repository .build/m2, the downloads and the logs are stored once). Whatever one build
rewrites in place (the Maven lock of the checkout, the staged Docker build context, the patched upstream source)
therefore lives in .build-local at the checkout's real root, which is never shared."""
import contextlib
import fcntl
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LOCAL = ROOT / '.build-local'


def local(name, base=LOCAL):
    """The path of name in this checkout's own build directory, which is created when missing. A symbolic link in
    its place would share one checkout's state with another, so it is refused."""
    if base.is_symlink():
        raise SystemExit(f'{base} is a symbolic link; it must be a directory of this checkout alone')
    base.mkdir(exist_ok=True)
    return base / name


@contextlib.contextmanager
def exclusive(path, announce=None):
    """Hold the exclusive lock on the file at path, which holds between processes; announce(message), when given,
    is called once if another holder is there first. A file that cannot be opened or locked raises."""
    with _held(path, fcntl.LOCK_EX, announce):
        yield


@contextlib.contextmanager
def shared(path, announce=None):
    """Hold the shared lock on the file at path: other shared holders are there at the same time, an exclusive
    holder is not. announce and failures are as for exclusive."""
    with _held(path, fcntl.LOCK_SH, announce):
        yield


@contextlib.contextmanager
def _held(path, mode, announce):
    with path.open('a') as lock:
        try:
            fcntl.flock(lock, mode | fcntl.LOCK_NB)
        except BlockingIOError:
            if announce:
                announce(f'Waiting for the lock {path}')
            fcntl.flock(lock, mode)
        yield
