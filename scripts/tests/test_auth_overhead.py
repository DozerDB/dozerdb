# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""The authentication overhead experiment of scripts/auth-overhead.py: its two configurations and what each sets, its
workloads, its command line, and the security share of a JFR profile."""
import contextlib
import importlib.util
import io
import json
import pathlib
import random
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

SCRIPTS = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
import overhead_harness as harness  # noqa: E402
spec = importlib.util.spec_from_file_location('auth_overhead', SCRIPTS / 'auth-overhead.py')
overhead = importlib.util.module_from_spec(spec)
spec.loader.exec_module(overhead)


class ConfigurationTests(unittest.TestCase):
    def test_off_then_native_with_off_as_the_baseline(self):
        self.assertEqual(list(overhead.CONFIGURATIONS), ['off', 'native'])
        self.assertEqual(overhead.AuthOverhead.baseline, 'off')

    def test_each_configuration_sets_authentication_explicitly(self):
        experiment = overhead.AuthOverhead()
        self.assertEqual(experiment.settings('off'), {'dbms.security.auth_enabled': 'false'})
        self.assertEqual(experiment.settings('native'), {'dbms.security.auth_enabled': 'true'})
        # The smoke helper writes dbms.security.auth_enabled itself: a configuration that did not set it would be
        # refused as foreign by the harness.
        conf = 'dbms.security.auth_enabled=true\n'
        for configuration in overhead.CONFIGURATIONS:
            own = set(harness.round_settings(experiment, configuration))
            self.assertEqual(harness.foreign_settings(conf, experiment.prefix, own), {})


class WorkloadTests(unittest.TestCase):
    def test_mixed_is_the_harness_workload(self):
        self.assertIs(overhead.WORKLOADS['mixed'], harness.OPERATIONS)

    def test_records_reads_a_hundred_records_and_draws_from_its_own_operations(self):
        operations = overhead.WORKLOADS['records']
        self.assertEqual(sum(weight for _, weight, _ in operations), 100)
        rng = random.Random(4)
        drawn = {harness.pick(rng, operations)[1] for _ in range(500)}
        self.assertEqual(drawn, {statement for _, _, statement in operations})
        self.assertIn('LIMIT 100', operations[0][2])

    def test_the_workload_and_the_bolt_api_are_chosen_on_the_command_line(self):
        args = overhead.argument_parser().parse_args(['--workload', 'records', '--api', 'bolt', '--clients', '1'])
        self.assertEqual((args.workload, args.api, args.clients), ('records', 'bolt', 1))
        self.assertEqual(overhead.argument_parser().parse_args([]).workload, 'mixed')


class IngestionTests(unittest.TestCase):
    def test_ingestion_schedule_alternates_configurations_for_both_paths(self):
        args = overhead.arguments(['--workload', 'ingest', '--api', 'bolt', '--clients', '1', '--rows', '17',
                                   '--batch-size', '3', '7', '--rounds', '2'])
        self.assertEqual(args.rows, 17)
        plan = list(overhead.ingestion_plan(args))
        self.assertEqual(len(plan), 16)
        for workload in ('csv', 'driver'):
            for size in (3, 7):
                self.assertEqual([(block, name) for path, batch, block, name in plan
                                  if path == workload and batch == size],
                                 [(0, 'off'), (0, 'native'), (1, 'native'), (1, 'off')])

    def test_ingestion_rejects_ambiguous_or_incomplete_plans(self):
        base = ['--workload', 'ingest', '--api', 'bolt', '--clients', '1']
        for options in (['--duet'], ['--clients', '2'], ['--rows', '0'], ['--batch-size', '4', '4'],
                        ['--batch-size', '0'], ['--warmup', '5'], ['--dur', '10']):
            with self.subTest(options=options), contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                overhead.arguments(base + options)

    def test_worker_counts_commits_and_partial_batches_and_propagates_errors(self):
        subprocess.run(['node', '--input-type=module', '-e', '''
            import { strict as assert } from 'node:assert';
            import { load } from './auth-ingest.mjs';
            const batches = [];
            const driver = async (_, {ids}) => {
                batches.push(ids);
                return { summary: { counters: { updates: () => ({nodesCreated: ids.length}) } } };
            };
            const result = await load(driver, 'driver', 5, 2, Number);
            assert.deepEqual(batches, [[0, 1], [2, 3], [4]]);
            assert.equal(result.committed, 5);
            assert.equal(result.batches, 3);
            await assert.rejects(load(async () => { throw Error('rollback') }, 'driver', 5, 2, Number), /rollback/);
            const csv = async () => ({ records: [{ toObject: () => ({ committed: 4, batches: 2, errors: 1 }) }] });
            await assert.rejects(load(csv, 'csv', 5, 2, Number), /incomplete/);
        '''], cwd=SCRIPTS, check=True)

    def test_verification_requires_every_expected_id_exactly_once(self):
        self.assertEqual(overhead.verify_contents(5, [5, 5, 5]), 5)
        for actual in ([4, 4, 4], [5, 4, 5], [5, 5, 4], [6, 5, 5]):
            with self.subTest(actual=actual), self.assertRaisesRegex(RuntimeError, 'contents'):
                overhead.verify_contents(5, actual)

    def test_output_counts_only_verified_rounds_and_fails_on_incomplete_work(self):
        with tempfile.TemporaryDirectory() as folder:
            output = pathlib.Path(folder) / 'ingestion.json'
            args = overhead.arguments(['--workload', 'ingest', '--api', 'bolt', '--clients', '1', '--rows', '5',
                                       '--batch-size', '2', '--rounds', '1', '--output', str(output)])
            with patch.object(harness, 'start_server') as start, patch.object(harness, 'discard') as discard, \
                    patch.object(harness, 'environment', return_value={}), patch.object(subprocess, 'run') as run:
                start.return_value.bolt = 7687
                start.return_value.query.return_value = [{'data': [{'row': [5, 5, 5]}]}]
                run.return_value.stdout = json.dumps(dict(committed=5, batches=3, errors=0,
                                                          seconds=2, rows_per_second=2.5))
                with contextlib.redirect_stdout(io.StringIO()):
                    overhead.run_ingestion(args)
                self.assertNotIn(harness.smoke.PASSWORD, str(run.call_args.args))
                report = json.loads(output.read_text())
                self.assertTrue(report['complete'])
                self.assertEqual([r['verified'] for r in report['rounds']], [5] * 4)
                self.assertEqual(discard.call_count, 4)
                start.return_value.query.return_value = [{'data': [{'row': [4, 4, 4]}]}]
                with contextlib.redirect_stdout(io.StringIO()), self.assertRaisesRegex(RuntimeError, 'contents'):
                    overhead.run_ingestion(args)
                report = json.loads(output.read_text())
                self.assertFalse(report['complete'])
                self.assertEqual(report['rounds'], [])
                self.assertEqual(discard.call_count, 5)


class ProfileTests(unittest.TestCase):
    def test_the_share_counts_security_frames_and_those_under_a_lock(self):
        stacks = [
            ['java.util.concurrent.locks.LockSupport.park', 'org.dozerdb.security.AuthorizationLease.acquireOutputPermit',
             'org.dozerdb.security.ResultRelease.onRecord'],
            ['org.dozerdb.security.NativePolicy.snapshot', 'org.dozerdb.security.NativeSecurityProvider.login'],
            ['org.eclipse.jetty.server.HttpConnection.onFillable'],
        ]
        share = overhead.security_share(stacks)
        self.assertEqual((share['samples'], share['security_samples'], share['monitor_samples']), (3, 2, 1))
        self.assertEqual(share['hottest'][0][1], 1)
        line = overhead.format_profile('native', share)
        self.assertTrue(line.startswith('PROFILE native: 2 of 3 CPU samples (66.667 %) in DozerDB security code, '
                                        '1 of them under a lock frame'), line)

    def test_profiles_of_the_rounds_merge(self):
        share = {'samples': 4, 'security_samples': 2, 'monitor_samples': 1, 'hottest': [('a', 2)]}
        merged = overhead.AuthOverhead().merge_profiles([share, share])
        self.assertEqual((merged['samples'], merged['security_samples'], merged['hottest']), (8, 4, [('a', 4)]))


if __name__ == '__main__':
    unittest.main()
