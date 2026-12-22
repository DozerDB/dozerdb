# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""The images a Dockerfile builds on, and whether each is pinned by digest.

A base named by tag alone is whatever the registry serves on the day of the build; named with its digest
(<name>:<tag>@sha256:<64 hex digits>) it is the same content at every build."""
import re

PINNED = re.compile(r'@sha256:[0-9a-f]{64}$')
FROM = re.compile(r'^\s*FROM\s+(?:--\S+\s+)*(\S+)(?:\s+AS\s+(\S+))?\s*$', re.IGNORECASE)
INSTRUCTION = re.compile(r'^\s*(?:COPY|ADD|RUN)\s', re.IGNORECASE)
SOURCE = re.compile(r'(?:--|[,\s])from=([^\s,]+)')
CONTINUATION = re.compile(r'\\[ \t]*\r?\n')
COMMENT = re.compile(r'^[ \t]*#.*(?:\r?\n|$)', re.MULTILINE)


def bases(text):
    """Every external image the Dockerfile text names, in order: the FROM images and the sources of COPY --from and
    RUN --mount from=, also when an instruction continues over several lines. Comment lines are dropped first, as
    Docker drops them: one inside a continued instruction does not end it, and one that ends in a backslash does not
    continue. Stages of the same file (by name or number) and scratch are not external."""
    found, stages = [], set()
    for line in CONTINUATION.sub(' ', COMMENT.sub('', text)).splitlines():
        stage = FROM.match(line)
        if stage:
            image, name = stage.groups()
            if image.lower() != 'scratch' and image.lower() not in stages:
                found.append(image)
            if name:
                stages.add(name.lower())
        elif INSTRUCTION.match(line):
            found.extend(source for source in SOURCE.findall(line)
                         if source.lower() not in stages and not source.isdigit())
    return found


def unpinned_bases(text):
    """The external images of the Dockerfile text that are not named with a SHA-256 digest."""
    return [image for image in bases(text) if not PINNED.search(image)]
