# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""Java runtime versions: how one is read from a runtime, and whether a runtime is at least a line's minimum.

A version is the dotted numbers of the runtime version string with an optional build (21.0.13.1+2); the release
name prefix (jdk-) and, after the build, -LTS are accepted and do not take part in the order. -LTS is the only part
after the build that Temurin GA runtimes print (21.0.13.1+2-LTS; a non-LTS feature release prints none, 22.0.2+9),
so any other text there (21.0.14+3-ea) and any pre-release part before the build (21.0.14-ea+1) is refused.
Trailing zeros do not change a version (21.0.13.0+9 is 21.0.13+9), and a patch release orders after the release it
patches whatever their builds (21.0.13+9 < 21.0.13.1+2).

The line manifest holds the minimum (java_minimum in release-line.toml): the first update of the image's Java
feature release that carries the security fixes the line requires. scripts/java-runtime-check.py compares the
image's runtime with it. The minimum is Temurin's build, so the runtime must also be Temurin's: its
java.vendor.version must start with Temurin- (the image's digest pin in docker/Dockerfile holds the vendor as well).
"""
from dataclasses import dataclass
import re

VERSION = re.compile(r'(?:jdk-)?([0-9]+(?:\.[0-9]+)*)(?:\+([0-9]+)(?:-LTS)?)?')
# Lines of `java -XshowSettings:properties -version`.
PROPERTY = re.compile(r'^\s*java\.runtime\.version = (\S+)\s*$', re.MULTILINE)
VENDOR_PROPERTY = re.compile(r'^\s*java\.vendor\.version = (\S+)\s*$', re.MULTILINE)
# The start of java.vendor.version of the one vendor whose builds the minimum names (Temurin-21.0.13.1+2).
VENDOR = 'Temurin-'
# The command, after the image's name, that makes a runtime print its properties.
PROBE = ('-XshowSettings:properties', '-version')


@dataclass(frozen=True)
class Version:
    """A runtime version in its order: the numbers without trailing zeros, then the build (none before any)."""
    numbers: tuple
    build: int = None

    def __lt__(self, other):
        return self.key < other.key

    @property
    def key(self):
        return self.numbers, -1 if self.build is None else self.build

    @property
    def feature(self):
        """The feature release, Java 21 or Java 17."""
        return self.numbers[0]


def parse(text):
    """The version a text names; ValueError when it names none."""
    found = VERSION.fullmatch(text or '')
    if not found:
        raise ValueError(f'{text!r} is not a Java version (such as 21.0.13.1+2)')
    numbers = [int(number) for number in found.group(1).split('.')]
    while len(numbers) > 1 and numbers[-1] == 0:
        numbers.pop()
    return Version(tuple(numbers), None if found.group(2) is None else int(found.group(2)))


def reported(output):
    """The runtime version in the output of `java -XshowSettings:properties -version`; None when it has none."""
    found = PROPERTY.search(output)
    return found.group(1) if found else None


def vendor(output):
    """The vendor version (Temurin-21.0.13.1+2) in the output of `java -XshowSettings:properties -version`; None
    when it has none."""
    found = VENDOR_PROPERTY.search(output)
    return found.group(1) if found else None


def problem(found, minimum, vendor_version):
    """What is wrong with a runtime that reports the version found and the vendor version vendor_version on a line
    whose minimum is minimum; None when it is Temurin's minimum or a newer update of the same feature release. A
    minimum names the update of one feature release that carries a fix, so a runtime of another feature release is
    a problem until the line's minimum is set for it."""
    least = parse(minimum)
    if not vendor_version:
        return f'the runtime reports no java.vendor.version; the minimum {minimum} is a {VENDOR[:-1]} build'
    if not vendor_version.startswith(VENDOR) or vendor_version == VENDOR:
        return f'the runtime is {vendor_version}, and the minimum {minimum} is a {VENDOR[:-1]} build'
    try:
        version = parse(found)
    except ValueError as exc:
        return f'the runtime reports {exc}'
    if version.feature != least.feature:
        return (f'{found} is Java {version.feature}, and the minimum {minimum} is for Java {least.feature}; set '
                f'java_minimum in release-line.toml to the fixed update of Java {version.feature}')
    if version < least:
        return f'{found} is older than the minimum {minimum}'
    return None
