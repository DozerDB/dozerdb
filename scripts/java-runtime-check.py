#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Check that a DozerDB Docker image's Java runtime is at least the minimum of this release line.

Usage: python3 scripts/java-runtime-check.py [--image dozerdb:calendar-local]

The image is the line's latest local build (local_image in release-line.toml) unless --image names another,
such as the published image after the push.

The minimum is java_minimum in release-line.toml, the first update of the image's Java feature release that
carries the security fixes the line requires; it is set there and nowhere else. The check runs the image's own
`java -XshowSettings:properties -version` (no server is started) and compares the runtime version it reports. An
older runtime fails, and so does a runtime of another feature release, whose fixed update the minimum does not
name, an early-access runtime, and a runtime whose java.vendor.version is not Temurin's. Exit status 0 and
`RESULT PASS` mean the image's runtime is Temurin's minimum or newer.
"""
import argparse
import subprocess
import sys

import java_runtime
import release_line
import wait_limit


def failure(image, minimum, run):
    """What is wrong with the image's runtime, or None; prints the PASS line of a runtime that holds."""
    command = ['docker', 'run', '--rm', '--entrypoint', 'java', image, *java_runtime.PROBE]
    limit = wait_limit.seconds()
    try:
        result = run(command, capture_output=True, text=True, timeout=limit)
    except subprocess.TimeoutExpired:
        return f'java did not report its version within {limit:g} s'
    output = (result.stderr or '') + (result.stdout or '')
    found = java_runtime.reported(output)
    if result.returncode != 0 or found is None:
        last = next((line.strip() for line in reversed(output.splitlines()) if line.strip()), 'no output')
        return f'java did not report its version (exit status {result.returncode}: {last})'
    vendor = java_runtime.vendor(output)
    problem = java_runtime.problem(found, minimum, vendor)
    if problem is None:
        print(f'PASS {image} java-runtime {found} {vendor} (minimum {minimum})', flush=True)
    return problem


def main(argv=None, minimum=None, run=subprocess.run):
    """minimum and run stand in for the manifest's java_minimum and for subprocess.run in the unit tests."""
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--image', help="the image to check (default: the line manifest's local_image)")
    args = parser.parse_args(argv)
    image = release_line.default_image(args.image)
    minimum = minimum or release_line.required_manifest().java_minimum
    found = failure(image, minimum, run)
    if found:
        print(f'FAIL {image} java-runtime: {found}', flush=True)
    print('RESULT', 'FAIL (1 checks)' if found else 'PASS')
    return 1 if found else 0


if __name__ == '__main__':
    sys.exit(main())
