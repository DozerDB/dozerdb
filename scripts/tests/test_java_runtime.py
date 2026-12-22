# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""The image's Java runtime against the line's minimum: versions (scripts/java_runtime.py), the check
(scripts/java-runtime-check.py), its gate row and the manifest field that holds the minimum."""
import contextlib
import importlib.util
import io
import pathlib
import subprocess
import sys
import unittest

SCRIPTS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
import java_runtime  # noqa: E402
import release_checks  # noqa: E402
import release_line  # noqa: E402

spec = importlib.util.spec_from_file_location('java_runtime_check', SCRIPTS / 'java-runtime-check.py')
check = importlib.util.module_from_spec(spec)
spec.loader.exec_module(check)

# What `java -XshowSettings:properties -version` prints (standard error), shortened to the lines around the ones read.
SETTINGS = '''Property settings:
    java.home = /opt/java/openjdk
    java.runtime.name = OpenJDK Runtime Environment
    java.runtime.version = {version}
    java.specification.version = 21
    java.vendor = Eclipse Adoptium
{vendor_line}    java.version = {release}
    java.vm.name = OpenJDK 64-Bit Server VM

openjdk version "{release}" 2026-10-20 LTS
OpenJDK Runtime Environment Temurin-{version} (build {version})
OpenJDK 64-Bit Server VM Temurin-{version} (build {version}, mixed mode, sharing)
'''


def settings(version, vendor='Temurin'):
    """SETTINGS for a runtime: java.version is the version without its build ('21.0.13.1' for '21.0.13.1+2-LTS');
    java.vendor.version is the vendor's name and the version without the optional part, or absent when vendor is None.
    """
    vendor_line = '' if vendor is None else f"    java.vendor.version = {vendor}-{version.split('-')[0]}\n"
    return SETTINGS.format(version=version, release=version.split('+')[0], vendor_line=vendor_line)


class VersionTests(unittest.TestCase):
    def test_a_version_is_its_numbers_and_its_build(self):
        self.assertEqual(java_runtime.parse('21.0.13.1+2'), java_runtime.Version((21, 0, 13, 1), 2))
        self.assertEqual(java_runtime.parse('17.0.21'), java_runtime.Version((17, 0, 21), None))

    def test_the_release_name_prefix_and_the_optional_part_are_not_part_of_the_order(self):
        self.assertEqual(java_runtime.parse('jdk-21.0.13.1+2'), java_runtime.parse('21.0.13.1+2-LTS'))

    def test_trailing_zeros_do_not_change_a_version(self):
        self.assertEqual(java_runtime.parse('21.0.13.0+9'), java_runtime.parse('21.0.13+9'))
        self.assertEqual(java_runtime.parse('21+35').numbers, (21,))

    def test_a_patch_release_is_newer_than_the_release_it_patches_whatever_the_builds(self):
        self.assertLess(java_runtime.parse('21.0.13+9'), java_runtime.parse('21.0.13.1+2'))
        self.assertLess(java_runtime.parse('21.0.13.1+2'), java_runtime.parse('21.0.14+7'))
        self.assertLess(java_runtime.parse('21.0.9+10'), java_runtime.parse('21.0.13+9'))

    def test_the_build_orders_two_builds_of_one_release(self):
        self.assertLess(java_runtime.parse('21.0.13.1+1'), java_runtime.parse('21.0.13.1+2'))
        self.assertLess(java_runtime.parse('21.0.13.1'), java_runtime.parse('21.0.13.1+1'))

    def test_the_feature_release_is_the_first_number(self):
        self.assertEqual(java_runtime.parse('17.0.21.1+2').feature, 17)

    def test_after_the_build_only_the_part_temurin_ga_runtimes_print_is_accepted(self):
        # Temurin GA runtimes report 21.0.13.1+2-LTS (an LTS feature release) or 22.0.2+9 (no optional part).
        self.assertEqual(java_runtime.parse('21.0.13.1+2-LTS'), java_runtime.Version((21, 0, 13, 1), 2))
        self.assertEqual(java_runtime.parse('22.0.2+9'), java_runtime.Version((22, 0, 2), 9))

    def test_an_early_access_or_other_pre_release_marker_is_refused_wherever_it_stands(self):
        for text in ('21.0.14+3-ea', '21.0.14-beta+3-ea', '21.0.14-ea', '21.0.14-ea+1', '21.0.14+3-LTS-ea',
                     '21.0.14+3-beta', '21.0.14+3-internal', '21.0.14+3-lts', '21.0.14+3-', '21.0.14-LTS'):
            with self.subTest(text=text), self.assertRaises(ValueError):
                java_runtime.parse(text)

    def test_text_after_the_long_term_support_mark_and_a_pre_release_before_the_build_are_refused(self):
        for text in ('21.0.13.1+2-LTS.1', '21.0.13.1+2-LTS-ea', '21.0.14-ea+3', '21.0.13.1-LTS', '22+1-ea'):
            with self.subTest(text=text), self.assertRaises(ValueError):
                java_runtime.parse(text)

    def test_text_that_is_no_version_is_refused(self):
        for text in ('', '21.x', 'latest', '21.0.13.1+', '+2', '21..1', 'Temurin-21.0.13+9'):
            with self.subTest(text=text), self.assertRaises(ValueError):
                java_runtime.parse(text)


class ReportedTests(unittest.TestCase):
    def test_the_runtime_version_is_read_from_the_property_settings(self):
        self.assertEqual(java_runtime.reported(settings('21.0.13+9-LTS')), '21.0.13+9-LTS')

    def test_output_without_the_property_reports_nothing(self):
        self.assertIsNone(java_runtime.reported('sh: java: not found\n'))

    def test_the_vendor_version_is_read_from_the_property_settings(self):
        self.assertEqual(java_runtime.vendor(settings('21.0.13.1+2-LTS')), 'Temurin-21.0.13.1+2')
        self.assertEqual(java_runtime.vendor(settings('21.0.13.1+2-LTS', 'Corretto')), 'Corretto-21.0.13.1+2')

    def test_output_without_the_vendor_version_reports_no_vendor(self):
        self.assertIsNone(java_runtime.vendor(settings('21.0.13.1+2-LTS', vendor=None)))


class ProblemTests(unittest.TestCase):
    MINIMUM = '21.0.13.1+2'

    @staticmethod
    def vendor(found):
        return 'Temurin-' + found.split('-')[0]

    def test_the_minimum_itself_and_anything_newer_of_its_feature_release_pass(self):
        for found in ('21.0.13.1+2-LTS', '21.0.13.1+3-LTS', '21.0.13.2+1', '21.0.14+7-LTS'):
            with self.subTest(found=found):
                self.assertIsNone(java_runtime.problem(found, self.MINIMUM, self.vendor(found)))

    def test_an_older_runtime_is_a_problem_that_names_both_versions(self):
        found = java_runtime.problem('21.0.13+9-LTS', self.MINIMUM, 'Temurin-21.0.13+9')
        self.assertIn('21.0.13+9-LTS', found)
        self.assertIn('older than the minimum 21.0.13.1+2', found)

    def test_an_older_build_of_the_minimum_release_is_a_problem(self):
        self.assertIn('older', java_runtime.problem('21.0.13.1+1-LTS', self.MINIMUM, 'Temurin-21.0.13.1+1'))

    def test_another_feature_release_is_a_problem_even_when_its_number_is_higher(self):
        # A minimum says which update of one feature release carries a fix; it says nothing about Java 25.
        found = java_runtime.problem('25.0.5+8-LTS', self.MINIMUM, 'Temurin-25.0.5+8')
        self.assertIn('Java 25', found)
        self.assertIn('java_minimum', found)

    def test_an_early_access_runtime_is_a_problem_even_with_a_higher_update_number(self):
        for found in ('21.0.14+3-ea', '21.0.14-beta+3-ea'):
            with self.subTest(found=found):
                self.assertIn('not a Java version', java_runtime.problem(found, self.MINIMUM, 'Temurin-21.0.14+3'))

    def test_a_runtime_of_another_vendor_is_a_problem_even_at_the_minimum(self):
        # The minimum is Temurin's first fixed build; the digest pin and this row both hold the vendor.
        found = java_runtime.problem('21.0.13.1+2-LTS', self.MINIMUM, 'Corretto-21.0.13.1.2')
        self.assertIn('Corretto-21.0.13.1.2', found)
        self.assertIn('Temurin', found)

    def test_a_runtime_that_reports_no_vendor_is_a_problem(self):
        for vendor in (None, '', 'Temurin', 'temurin-21.0.13.1+2', 'NotTemurin-21.0.13.1+2'):
            with self.subTest(vendor=vendor):
                self.assertIn('Temurin', java_runtime.problem('21.0.13.1+2-LTS', self.MINIMUM, vendor))

    def test_a_vendor_prefix_alone_or_another_vendors_name_is_a_problem(self):
        for vendor in ('Temurin-', 'Zulu21.50+19-CA'):
            with self.subTest(vendor=vendor):
                found = java_runtime.problem('21.0.13.1+2-LTS', self.MINIMUM, vendor)
                self.assertIn(vendor, found)
                self.assertIn('Temurin', found)

    def test_a_pre_release_of_a_newer_feature_release_is_a_problem(self):
        self.assertIn('not a Java version', java_runtime.problem('22+1-ea', self.MINIMUM, 'Temurin-22+1'))

    def test_a_runtime_version_that_cannot_be_read_is_a_problem(self):
        self.assertIn('not a Java version', java_runtime.problem('unknown', self.MINIMUM, 'Temurin-21.0.13.1+2'))


def runner(output, exit_status=0):
    """A stand-in for subprocess.run that records the command and answers with output on standard error."""
    calls = []

    def run(command, **options):
        calls.append(command)
        return subprocess.CompletedProcess(command, exit_status, stdout='', stderr=output)
    run.calls = calls
    return run


class CheckTests(unittest.TestCase):
    def run_check(self, output, minimum='21.0.13.1+2', exit_status=0):
        run = runner(output, exit_status)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            status = check.main(['--image', 'dozerdb:probe'], minimum=minimum, run=run)
        return status, out.getvalue().splitlines(), run.calls

    def test_an_image_with_an_older_runtime_fails_naming_the_image_and_both_versions(self):
        status, lines, _ = self.run_check(settings('21.0.13+9-LTS'))
        self.assertEqual(status, 1)
        self.assertEqual(lines[-1], 'RESULT FAIL (1 checks)')
        self.assertIn('FAIL dozerdb:probe java-runtime: 21.0.13+9-LTS is older than the minimum 21.0.13.1+2',
                      lines[0])

    def test_an_image_at_the_minimum_passes(self):
        status, lines, _ = self.run_check(settings('21.0.13.1+2-LTS'))
        self.assertEqual(status, 0)
        self.assertEqual(lines, ['PASS dozerdb:probe java-runtime 21.0.13.1+2-LTS Temurin-21.0.13.1+2 '
                                 '(minimum 21.0.13.1+2)', 'RESULT PASS'])

    def test_an_early_access_runtime_fails_even_with_a_higher_update_number(self):
        for version in ('21.0.14-ea', '21.0.14-ea+1', '21.0.14+3-ea', '21.0.14-beta+3-ea'):
            with self.subTest(version=version):
                status, lines, _ = self.run_check(settings(version))
                self.assertEqual(status, 1)
                self.assertEqual(lines[-1], 'RESULT FAIL (1 checks)')

    def test_an_image_with_another_vendors_runtime_fails_even_at_the_minimum(self):
        status, lines, _ = self.run_check(settings('21.0.13.1+2-LTS', 'Corretto'))
        self.assertEqual(status, 1)
        self.assertIn('FAIL dozerdb:probe java-runtime: ', lines[0])
        self.assertIn('Corretto-21.0.13.1+2', lines[0])
        self.assertEqual(lines[-1], 'RESULT FAIL (1 checks)')

    def test_an_image_whose_runtime_reports_no_vendor_fails(self):
        status, lines, _ = self.run_check(settings('21.0.13.1+2-LTS', vendor=None))
        self.assertEqual(status, 1)
        self.assertIn('java.vendor.version', lines[0])
        self.assertEqual(lines[-1], 'RESULT FAIL (1 checks)')

    def test_the_runtime_is_asked_for_its_version_in_the_image_without_the_entrypoint(self):
        _, _, calls = self.run_check(settings('21.0.13.1+2-LTS'))
        self.assertEqual(calls, [['docker', 'run', '--rm', '--entrypoint', 'java', 'dozerdb:probe',
                                  '-XshowSettings:properties', '-version']])

    def test_an_image_whose_java_does_not_answer_fails(self):
        status, lines, _ = self.run_check('exec: "java": executable file not found in $PATH', exit_status=127)
        self.assertEqual(status, 1)
        self.assertIn('FAIL dozerdb:probe java-runtime: java did not report its version (exit status 127', lines[0])
        self.assertEqual(lines[-1], 'RESULT FAIL (1 checks)')

    def test_the_outcome_is_the_one_the_gate_reads(self):
        status, lines, _ = self.run_check(settings('21.0.13+9-LTS'))
        self.assertEqual(release_checks.outcome('\n'.join(lines), status, True).status, 'FAIL')
        status, lines, _ = self.run_check(settings('21.0.13.1+2-LTS'))
        self.assertEqual(release_checks.outcome('\n'.join(lines), status, True).status, 'PASS')


class GateRowTests(unittest.TestCase):
    def test_the_gate_runs_the_check_against_the_image_under_test(self):
        row = release_checks.CHECKS[release_checks.NAMES.index('java-runtime')]
        command = row.command(release_checks.Context(image='dozerdb:calendar-local'))
        self.assertEqual(command[1:], ['scripts/java-runtime-check.py', '--image', 'dozerdb:calendar-local'])
        self.assertTrue(row.result_line)
        self.assertFalse(row.stack)

    def test_the_row_is_timed_like_every_other_check(self):
        self.assertIn('java-runtime', release_checks.MEASURED)

    def test_a_docker_run_that_never_answers_is_a_failure(self):
        def hang(command, **options):
            raise subprocess.TimeoutExpired(command, options['timeout'])
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            status = check.main(['--image', 'dozerdb:probe'], minimum='21.0.13.1+2', run=hang)
        self.assertEqual(status, 1)
        self.assertIn('java did not report its version within', out.getvalue())
        self.assertEqual(out.getvalue().splitlines()[-1], 'RESULT FAIL (1 checks)')

    def test_the_check_takes_its_minimum_from_the_manifest_alone(self):
        # One place per line: the command line carries no version, and the script has no option for one.
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            check.main(['--image', 'dozerdb:probe', '--minimum', '21.0.1'], minimum='21.0.13.1+2', run=runner(''))


class ManifestTests(unittest.TestCase):
    def manifest_text(self):
        return release_line.MANIFEST.read_text()

    def test_the_repository_manifest_declares_a_minimum_of_the_java_feature_release_its_image_ships(self):
        manifest = release_line.load_manifest(release_line.MANIFEST)
        self.assertEqual(java_runtime.parse(manifest.java_minimum).feature, 21)

    def test_a_manifest_without_the_minimum_is_refused(self):
        text = '\n'.join(line for line in self.manifest_text().splitlines() if not line.startswith('java_minimum'))
        with self.assertRaises(release_line.ManifestError) as refused:
            release_line.parse_manifest(text)
        self.assertIn('java_minimum: missing', str(refused.exception))

    def test_a_minimum_that_is_no_java_version_is_refused(self):
        manifest = release_line.load_manifest(release_line.MANIFEST)
        text = self.manifest_text().replace(f'java_minimum = "{manifest.java_minimum}"', 'java_minimum = "newest"')
        with self.assertRaises(release_line.ManifestError) as refused:
            release_line.parse_manifest(text)
        self.assertIn('java_minimum:', str(refused.exception))
        self.assertIn('not a Java version', str(refused.exception))


if __name__ == '__main__':
    unittest.main()
