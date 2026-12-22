#!/usr/bin/env python3
# Copyright (c) DozerDB
# ALL RIGHTS RESERVED.
#
# DozerDb is free software: you can redistribute it and/or modify
# it under the terms of the GNU General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
"""Measure the throughput and latency cost of native authentication and authorization on a packaged DozerDB.

Usage: python3 scripts/auth-overhead.py [distribution|plugin] [--rounds 3] [--warmup 20] [--duration 60]
       [--clients 16] [--api query|tx|bolt] [--workload mixed|records] [--duet] [--output results.json]
       [--profile DIR]
       python3 scripts/auth-overhead.py --workload ingest --api bolt --clients 1 --rows 100000
           --batch-size 100 1000 --rounds 5 --output ingest.json

Ingestion runs both LOAD CSV with CALL IN TRANSACTIONS and driver batches with the same IDs on fresh stores.
The window includes first compilation and ingestion through final commit. Login, CSV preparation and independent
HTTP verification fall outside it. The fixed workload has no warm-up or duration. Failed rounds abort the run.

Runs the shared overhead harness (scripts/overhead_harness.py: fresh packaged servers per round, alternating blocks
or --duet side by side, paired and unpaired 95 % intervals for the throughput and the median and 99th percentile
latency, optional JFR recording) against two configurations:

  off     dbms.security.auth_enabled=false: no login, no authorization lease, no result release gate
  native  dbms.security.auth_enabled=true (the packaged default): every login reads the user from the system
          database, every transaction is admitted under the current policy, and
          every result record and every commit takes the policy's ordering monitor

The clients log in as the initial administrator. --api query (the HTTP Query API) and tx authenticate every request,
so they measure login and authorization together; --api bolt logs in once per client connection and runs one
auto-commit transaction per operation, so it measures authorization per transaction. --workload mixed is the
harness's read and write mix (one to four records per read); records reads a hundred records per query, to weigh the
per-record release check. Contention is the number of concurrent clients: --clients 1 has none, --clients 16 or more
makes every server thread compete for the monitor. There is no budget and no RESULT line: the measurement record,
with the threshold that decides whether the cost asks for a cache, is kept by the maintainers.
"""

import collections
import json
import os
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import overhead_harness as harness  # noqa: E402  (the harness shared with the metrics and query-log scripts)
import wait_limit  # noqa: E402

CONFIGURATIONS = {
    'off': 'dbms.security.auth_enabled=false',
    'native': 'dbms.security.auth_enabled=true (the packaged default): native users, roles and privileges',
}
WORKLOADS = {
    'mixed': harness.OPERATIONS,
    # A hundred records per read through the index, from a random starting id; ten percent writes as in mixed.
    'records': [
        ('read', 90, 'MATCH (p:Person) WHERE p.id >= $id RETURN p.id, p.name ORDER BY p.id LIMIT 100'),
        ('write', 10, 'MATCH (p:Person {id: $id}) SET p.visits = p.visits + 1'),
    ],
}
SECURITY_PACKAGES = ('org.dozerdb.security.', 'org.neo4j.kernel.impl.api.AuthorizedKernelTransaction')
JDK_PACKAGES = ('java.', 'jdk.', 'sun.')


class AuthOverhead(harness.Experiment):
    """Authentication off against native authentication and authorization; the share of CPU samples in DozerDB's
    security code with --profile."""
    configurations = CONFIGURATIONS
    baseline = 'off'
    prefix = 'dbms.security.auth_enabled'

    def settings(self, configuration):
        return {'dbms.security.auth_enabled': 'false' if configuration == 'off' else 'true'}

    def classify(self, stacks):
        return security_share(stacks)

    def describe_profile(self, label, share):
        return format_profile(label, share)

    def merge_profiles(self, shares):
        merged = {'samples': 0, 'security_samples': 0, 'monitor_samples': 0, 'hottest': collections.Counter()}
        for share in shares:
            for key in ('samples', 'security_samples', 'monitor_samples'):
                merged[key] += share[key]
            merged['hottest'].update(dict(share['hottest']))
        return {**merged, 'hottest': merged['hottest'].most_common()}


def security_share(stacks):
    """Classify CPU samples: DozerDB security code (any frame of it, its topmost such frame the hot spot), and of
    those the samples waiting for or holding a monitor (a JDK lock frame above the security frame)."""
    hottest = collections.Counter()
    monitor = 0
    for frames in stacks:
        top = next((frame for frame in frames if frame.startswith(SECURITY_PACKAGES)), None)
        if not top:
            continue
        hottest[top] += 1
        above = frames[:frames.index(top)]
        if any('locks' in frame or 'Monitor' in frame for frame in above):
            monitor += 1
    return {'samples': len(stacks), 'security_samples': sum(hottest.values()), 'monitor_samples': monitor,
            'hottest': hottest.most_common()}


def format_profile(configuration, share):
    total = share['samples'] or 1
    hottest = ', '.join(f'{frame} {count}' for frame, count in share['hottest'][:5])
    return (f"PROFILE {configuration}: {share['security_samples']} of {share['samples']} CPU samples "
            f"({100 * share['security_samples'] / total:.3f} %) in DozerDB security code, "
            f"{share['monitor_samples']} of them under a lock frame" + (f'; hottest: {hottest}' if hottest else ''))


EXPERIMENT = AuthOverhead()


def argument_parser():
    parser = harness.argument_parser(__doc__.split('\n', 1)[0], 'DozerDB security')
    parser.add_argument('--workload', choices=[*WORKLOADS, 'ingest'], default='mixed',
                        help="the operations: mixed (default), reads of a hundred records, or fixed ingestion runs")
    parser.add_argument('--rows', type=int, help='rows per ingestion run (default 100000)')
    parser.add_argument('--batch-size', nargs='+', type=int, help='ingestion batch sizes (default 100 1000)')
    return parser


def arguments(argv):
    parser = argument_parser()
    timed = {name: parser.get_default(name) for name in ('warmup', 'duration', 'seed')}
    parser.set_defaults(**dict.fromkeys(timed))
    args = parser.parse_args(argv)
    if args.workload == 'ingest':
        if args.api != 'bolt' or args.clients != 1 or args.duet or args.profile:
            parser.error('ingestion requires --api bolt --clients 1 without --duet or --profile')
        if any(getattr(args, option) is not None for option in timed):
            parser.error('ingestion uses fixed inputs and row counts, omit --warmup, --duration and --seed')
        args.rows = 100000 if args.rows is None else args.rows
        args.batch_size = args.batch_size or [100, 1000]
        if args.rounds < 1 or args.rows < 1 or any(size < 1 or size > args.rows for size in args.batch_size):
            parser.error('use positive rounds and rows with batch sizes between 1 and the row count')
        if len(set(args.batch_size)) != len(args.batch_size):
            parser.error('batch sizes must be distinct')
    elif args.rows is not None or args.batch_size is not None:
        parser.error('--rows and --batch-size require --workload ingest')
    else:
        for name, default in timed.items():
            if getattr(args, name) is None:
                setattr(args, name, default)
    return args


def ingestion_plan(args):
    for path in ('csv', 'driver'):
        for size in args.batch_size:
            for block, configuration in harness.schedule(CONFIGURATIONS, args.rounds):
                yield path, size, block, configuration


def verify_contents(rows, counts):
    # Exactly N distinct integer IDs in [0,N) among exactly N records proves equality with the input.
    if counts != [rows, rows, rows]:
        raise RuntimeError(f'Unexpected ingestion contents (total, distinct, in range): {counts}, expected {rows} each')
    return rows


class Ingestion(AuthOverhead):
    def __init__(self, rows):
        self.rows = rows

    def settings(self, configuration):
        return {**super().settings(configuration), 'server.directories.import': 'import'}

    def prepare(self, configuration, home):
        folder = home / 'import'
        folder.mkdir(exist_ok=True)
        with (folder / 'auth-ingest.csv').open('w') as csv:
            csv.writelines(f'{i}\n' for i in range(self.rows))


def ingest(server, path, rows, size):
    config = {'url': harness.endpoint(server, 'bolt'), 'password': harness.smoke.PASSWORD,
              'path': path, 'rows': rows, 'size': size}
    worker = Path(__file__).with_name('auth-ingest.mjs')
    process = subprocess.run(['node', str(worker)], input=json.dumps(config), check=True,
                             stdout=subprocess.PIPE, text=True, timeout=wait_limit.seconds())
    result = json.loads(process.stdout)
    query = ('MATCH (n:AuthIngest) RETURN count(*), count(DISTINCT n.id), '
             f'count(CASE WHEN n.id IS :: INTEGER NOT NULL AND 0 <= n.id < {rows} THEN 1 END)')
    counts = server.query(query)[0]['data'][0]['row']
    return {**result, 'verified': verify_contents(rows, counts)}


def run_ingestion(args):
    experiment = Ingestion(args.rows)
    report = {'environment': harness.environment(), 'mode': args.mode, 'rows': args.rows,
              'batch_sizes': args.batch_size, 'blocks': args.rounds, 'complete': False, 'rounds': []}

    def save():
        if args.output:
            args.output.write_text(json.dumps(report, indent=2) + '\n')

    save()
    print('INGEST', report, flush=True)
    for path, size, block, configuration in ingestion_plan(args):
        run = dict(path=path, batch_size=size, block=block, configuration=configuration, load=os.getloadavg())
        print('RUN', run, flush=True)
        try:
            server = harness.start_server(args.mode, experiment, configuration)
            try:
                result = ingest(server, path, args.rows, size)
            finally:
                harness.discard(server, args)
        except Exception as failure:
            report['failure'] = {**run, 'error': str(failure)}
            save()
            raise
        report['rounds'].append({**run, **result})
        print('VERIFIED', result, flush=True)
        save()
    report['complete'] = True
    save()


def main():
    args = arguments(sys.argv[1:])
    if args.workload == 'ingest':
        return run_ingestion(args)
    EXPERIMENT.operations = WORKLOADS[args.workload]
    print(f'WORKLOAD {args.workload}: ' + '; '.join(f'{kind} {weight} % {statement}'
                                                    for kind, weight, statement in EXPERIMENT.operations), flush=True)
    harness.run(EXPERIMENT, list(CONFIGURATIONS), args)


if __name__ == '__main__':
    main()
