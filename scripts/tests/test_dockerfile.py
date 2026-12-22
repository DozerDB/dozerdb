# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The images a Dockerfile builds on and their digests (scripts/dockerfile.py)."""
import pathlib
import sys
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parents[1]
ROOT = SCRIPTS.parent
sys.path.insert(0, str(SCRIPTS))
import dockerfile  # noqa: E402


DIGEST = '@sha256:' + 'a' * 64


class PinnedBaseTests(unittest.TestCase):
    """Every image a Dockerfile builds on is named with its digest, so a rebuild cannot take another base."""

    def test_a_base_and_a_copy_source_without_a_digest_are_named(self):
        text = ('FROM debian:trixie-slim AS build\n'
                f'FROM --platform=linux/amd64 debian:trixie-slim{DIGEST}\n'
                'COPY --from=eclipse-temurin:21 /opt /opt\n'
                f'COPY --chown=1:1 --from=eclipse-temurin:21{DIGEST} /opt /opt\n')
        self.assertEqual(dockerfile.unpinned_bases(text), ['debian:trixie-slim', 'eclipse-temurin:21'])

    def test_a_stage_of_the_same_file_and_scratch_need_no_digest(self):
        text = (f'FROM debian:trixie-slim{DIGEST} AS build\nFROM scratch\nFROM build AS final\n'
                'COPY --from=build /a /a\nCOPY --from=0 /b /b\n# FROM debian:trixie-slim\n')
        self.assertEqual(dockerfile.unpinned_bases(text), [])

    def test_a_digest_of_another_form_is_not_a_pin(self):
        self.assertEqual(dockerfile.unpinned_bases('FROM debian@sha256:abc\nfrom debian:12@sha1:' + 'a' * 64 + '\n'),
                         ['debian@sha256:abc', 'debian:12@sha1:' + 'a' * 64])

    def test_the_dockerfiles_of_this_checkout_pin_every_base(self):
        for path in ('docker/Dockerfile', 'scripts/stack/oidc-runner/Dockerfile'):
            with self.subTest(path):
                self.assertEqual(dockerfile.unpinned_bases((ROOT / path).read_text()), [])

    def test_the_bases_of_the_image_are_the_two_pinned_ones(self):
        bases = dockerfile.bases((ROOT / 'docker/Dockerfile').read_text())
        self.assertEqual([base.split('@')[0] for base in bases], ['debian:trixie-slim', 'eclipse-temurin:21'])

    def test_a_source_on_a_continuation_line_is_seen(self):
        text = (f'FROM debian:trixie-slim{DIGEST}\n'
                'COPY --chown=1:1 \\\n    --from=eclipse-temurin:21 \\\n    /opt /opt\n'
                'RUN --mount=type=bind,target=/tools, \\\n    from=busybox:1.37 true\n'
                'FROM \\\n    alpine:3.22 AS last\n')
        self.assertEqual(dockerfile.unpinned_bases(text), ['eclipse-temurin:21', 'busybox:1.37', 'alpine:3.22'])

    def test_a_comment_line_inside_a_continued_instruction_does_not_hide_its_source(self):
        text = (f'FROM debian:trixie-slim{DIGEST}\n'
                'COPY \\\n  # the runtime\n    --from=eclipse-temurin:21 \\\n    /opt /opt\n')
        self.assertEqual(dockerfile.unpinned_bases(text), ['eclipse-temurin:21'])

    def test_a_comment_that_ends_in_a_backslash_does_not_swallow_the_next_instruction(self):
        text = '# built on Debian \\\nFROM debian:trixie-slim\n  # and \\\nCOPY --from=busybox:1.37 /bin /bin\n'
        self.assertEqual(dockerfile.unpinned_bases(text), ['debian:trixie-slim', 'busybox:1.37'])


if __name__ == '__main__':
    unittest.main()
