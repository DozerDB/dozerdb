"""The overhead harness: measure the throughput and latency cost of a DozerDB module or setting on a packaged server.

The metrics overhead script (metrics-overhead.py) and the query-log overhead script import this module and add
only what they measure: the configurations of their module, what each one sets, and what they observe per round.
The harness runs the rest: fresh packaged servers per round through the smoke helper, the fixed read and write
workload over the HTTP Query API (or Bolt, through the Node driver of scripts/overhead-bolt-worker.mjs), the
configurations in alternating blocks (A B, B A, A B, ...; with three:
A B C, C B A, ...) or side by side with --duet (duet benchmarking: interference reaches every configuration
alike), the statistics (per-block paired ratios and unpaired means, each with a 95 % confidence interval, for the
throughput and for the median and 99th percentile latency of a request), the optional JFR recording of every
measured window, and the report. Standard library only.
"""
import argparse
import collections
import http.client
import json
import math
import multiprocessing
import os
import platform
import random
import shutil
import statistics
import subprocess
import sys
import threading
import time
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import smoke  # noqa: E402  (the packaged-server helper of the release gate)

STACK_DEPTH = 128  # frames per JFR stack: enough to find a module's frame under the hot JDK and library ones

# Two-sided 95 % quantiles of Student's t by degrees of freedom; a fractional or missing df takes the next lower
# entry, which widens the interval (conservative).
T95 = {1: 12.706, 2: 4.303, 3: 3.182, 4: 2.776, 5: 2.571, 6: 2.447, 7: 2.365, 8: 2.306, 9: 2.262, 10: 2.228,
       11: 2.201, 12: 2.179, 13: 2.160, 14: 2.145, 15: 2.131, 16: 2.120, 17: 2.110, 18: 2.101, 19: 2.093,
       20: 2.086, 21: 2.080, 22: 2.074, 23: 2.069, 24: 2.064, 25: 2.060, 26: 2.056, 27: 2.052, 28: 2.048,
       29: 2.045, 30: 2.042, 40: 2.021, 60: 2.000, 120: 1.980}

# Identical in every configuration: a fixed heap avoids resizing noise, the page cache holds the data set.
MEMORY = {
    'server.memory.heap.initial_size': '1g',
    'server.memory.heap.max_size': '1g',
    'server.memory.pagecache.size': '256m',
}
PEOPLE = 10_000
SETUP = [
    'CREATE CONSTRAINT person_id IF NOT EXISTS FOR (p:Person) REQUIRE p.id IS UNIQUE',
    'CALL db.awaitIndexes(300)',
    f"UNWIND range(0, {PEOPLE - 1}) AS i CREATE (:Person {{id: i, name: 'person-' + i, visits: 0}})",
    f'UNWIND range(0, {PEOPLE - 1}) AS i MATCH (a:Person {{id: i}}), (b:Person {{id: (i * 7919 + 1) % {PEOPLE}}}) '
    'CREATE (a)-[:KNOWS]->(b)',
    f'UNWIND range(0, {PEOPLE - 1}) AS i MATCH (a:Person {{id: i}}), (b:Person {{id: (i * 104729 + 7) % {PEOPLE}}}) '
    'CREATE (a)-[:KNOWS]->(b)',
]
# The workload: (kind, weight, statement). Eighty percent reads, twenty percent writes.
OPERATIONS = [
    ('read', 40, 'MATCH (p:Person {id: $id}) RETURN p.name, p.visits'),
    ('read', 30, 'MATCH (:Person {id: $id})-[:KNOWS]->(f) RETURN f.id, f.name'),
    ('read', 10, 'MATCH (:Person {id: $id})-[:KNOWS*1..2]->(f) RETURN count(f)'),
    ('write', 15, 'MATCH (p:Person {id: $id}) SET p.visits = p.visits + 1'),
    ('write', 5, 'CREATE (:Event {person: $id, seq: $seq})'),
]
WEIGHTS = sum(weight for _, weight, _ in OPERATIONS)
# Latencies are counted in buckets of 10 microseconds: (bucket, count) pairs merge across clients exactly.
LATENCY_BUCKETS_PER_MS = 100
BOLT_WORKER = Path(__file__).resolve().with_name('overhead-bolt-worker.mjs')



# ---------------------------------------------------------------- what a script measures

class Experiment:
    """What an overhead script measures; the harness runs it. A module's script subclasses this and overrides what
    its module needs, every method defaulting to nothing.

    `configurations` maps each configuration's name to what it sets (printed as CONFIGURATION lines), in the order
    of a forward block; `baseline` is the configuration the others are compared with; `prefix` names the settings
    the configurations vary (`server.metrics.`): a packaged neo4j.conf that sets one of them would make the
    configurations differ in more than the one setting, so the harness refuses to run.
    """
    configurations = {}
    baseline = 'off'
    prefix = ''
    # The workload: (kind, weight, statement) with kind read or write; an experiment may measure another.
    operations = OPERATIONS

    def settings(self, configuration):
        """The neo4j.conf settings of the configuration's server, beside the common memory settings."""
        return {}

    def prepare(self, configuration, home):
        """Files the configuration's server needs under its home before it starts (a logging configuration in
        conf/, ...); the neo4j.conf is already written."""

    def prometheus(self, configuration):
        """Whether the configuration's server opens the Prometheus endpoint, scraped once per second."""
        return False

    def observe(self, configuration, server):
        """Extra fields of a round's result, read from the server after the measured window (JMX MBeans, ...)."""
        return {}

    def describe(self, result):
        """The observed fields as text for the ROUND line, or None."""
        return None

    def classify(self, stacks):
        """A measured window's JFR stacks (top frame first) as the module's share of CPU samples, or None."""
        return None

    def describe_profile(self, label, share):
        """The PROFILE line of a share, under the ROUND line and, merged over the rounds, in the summary."""
        return None

    def merge_profiles(self, shares):
        """One share for the shares of a configuration's rounds."""
        return None

    def judge(self, configuration, low, high):
        """A verdict line on a configuration's paired interval against the baseline, or None. A line starting
        with RESULT closes the summary; any other follows the configuration's DELTA line."""
        return None


# ---------------------------------------------------------------- blocks and statistics (pure)

def schedule(configurations, rounds):
    """Blocks of every configuration, alternately forward and reversed (A B, B A, A B ...): one block per round.

    Returns a list of (block, configuration) pairs; each block holds every configuration exactly once.
    """
    if rounds < 1 or not configurations:
        raise ValueError('need at least one round and one configuration')
    order = []
    for block in range(rounds):
        names = list(configurations) if block % 2 == 0 else list(reversed(configurations))
        order.extend((block, name) for name in names)
    return order


def t95(df):
    """The two-sided 95 % quantile of Student's t for df degrees of freedom (next lower table entry)."""
    if df < 1:
        raise ValueError(f'degrees of freedom must be at least 1: {df}')
    if df >= 1000:
        return 1.960
    return T95[max(d for d in T95 if d <= df)]


def summarize(values):
    """Mean, sample standard deviation and coefficient of variation in percent of a configuration's rounds."""
    mean = statistics.fmean(values)
    stdev = statistics.stdev(values) if len(values) > 1 else 0.0
    return {'n': len(values), 'mean': mean, 'stdev': stdev, 'cv_percent': 100 * stdev / mean if mean else 0.0,
            'min': min(values), 'max': max(values)}


def paired_delta(baseline, candidate):
    """Throughput change of candidate over baseline in percent, from per-block ratios (rounds paired by block).

    Returns (mean, low, high) of the 95 % confidence interval; low and high are None with fewer than two pairs.
    """
    if len(baseline) != len(candidate) or not baseline:
        raise ValueError('paired rounds must be non-empty and of equal number')
    changes = [100 * (c / b - 1) for b, c in zip(baseline, candidate)]
    mean = statistics.fmean(changes)
    if len(changes) < 2:
        return mean, None, None
    half = t95(len(changes) - 1) * statistics.stdev(changes) / math.sqrt(len(changes))
    return mean, mean - half, mean + half


def unpaired_delta(baseline, candidate):
    """Throughput change of the candidate's mean over the baseline's in percent with Welch's 95 % interval."""
    mb, mc = statistics.fmean(baseline), statistics.fmean(candidate)
    mean = 100 * (mc / mb - 1)
    if len(baseline) < 2 or len(candidate) < 2:
        return mean, None, None
    vb, vc = statistics.variance(baseline) / len(baseline), statistics.variance(candidate) / len(candidate)
    if vb + vc == 0:
        return mean, mean, mean
    df = (vb + vc) ** 2 / (vb ** 2 / (len(baseline) - 1) + vc ** 2 / (len(candidate) - 1))
    half = 100 * t95(math.floor(df)) * math.sqrt(vb + vc) / mb
    return mean, mean - half, mean + half


def verdict(low, high, budget):
    """Decide a budget (a throughput cost in percent) from a confidence interval of the throughput change in
    percent (negative is a cost).

    MET when even the interval's worst end costs less than the budget; EXCEEDED when even its best end costs more;
    otherwise INCONCLUSIVE, with the largest cost the data supports.
    """
    if low is None:
        return 'INCONCLUSIVE', 'a single round per configuration has no spread; run more rounds'
    worst, best = -low, -high
    if worst < budget:
        return 'MET', f'the cost is below {worst:.2f} % at 95 % confidence, under the {budget:g} % budget'
    if best > budget:
        return 'EXCEEDED', f'the cost is above {best:.2f} % at 95 % confidence, over the {budget:g} % budget'
    return 'INCONCLUSIVE', (f'the noise of this machine is larger than the {budget:g} % budget; '
                            f'the data supports a cost of at most {worst:.2f} %')


def interval(low, high):
    return 'n/a' if low is None else f'{low:+.2f} % .. {high:+.2f} %'


# ---------------------------------------------------------------- workload

def pick(rng, operations=OPERATIONS):
    """The next operation of a worker's deterministic sequence: (kind, statement, parameters)."""
    roll = rng.randrange(sum(weight for _, weight, _ in operations))
    for kind, weight, statement in operations:
        if roll < weight:
            return kind, statement, {'id': rng.randrange(PEOPLE), 'seq': rng.randrange(1 << 30)}
        roll -= weight
    raise AssertionError('weights exhausted')


def request_body(api, statement, parameters):
    """The JSON body for the Query API (`query`) or the transactional endpoint (`tx`)."""
    if api == 'query':
        return {'statement': statement, 'parameters': parameters}
    return {'statements': [{'statement': statement, 'parameters': parameters}]}


def percentile(histogram, fraction):
    """The latency in milliseconds below which the given fraction of the requests of a histogram fall (nearest
    rank), or None for an empty histogram. The histogram maps a bucket (LATENCY_BUCKETS_PER_MS per millisecond) to
    its count."""
    total = sum(histogram.values())
    if not total:
        return None
    rank = max(1, math.ceil(fraction * total))
    seen = 0
    for bucket in sorted(histogram):
        seen += histogram[bucket]
        if seen >= rank:
            return bucket / LATENCY_BUCKETS_PER_MS
    raise AssertionError('rank beyond the histogram')


def bucket(seconds):
    """The histogram bucket of a latency given in seconds."""
    return round(seconds * 1000 * LATENCY_BUCKETS_PER_MS)


def epoch(instant):
    """A time.monotonic() instant as Unix time in milliseconds, for a worker process that is not Python."""
    return (time.time() + instant - time.monotonic()) * 1000


def worker(tag, url, api, authorization, seed, start, warm_end, end, queue, operations=OPERATIONS):
    """One client: a keep-alive connection running the deterministic operation sequence until end, counting the
    requests that complete in the measured window and their latencies."""
    if api == 'bolt':
        queue.put(bolt_worker(tag, url, seed, start, warm_end, end, operations))
        return
    rng = random.Random(seed)
    host, port = url.removeprefix('http://').split(':')
    connection = http.client.HTTPConnection(host, int(port), timeout=30)
    path = '/db/neo4j/query/v2' if api == 'query' else '/db/neo4j/tx/commit'
    headers = {'Content-Type': 'application/json', 'Accept': 'application/json', 'Authorization': authorization}
    counts = {'read': 0, 'write': 0, 'errors': 0, 'late': 0}
    latency = collections.Counter()
    middle = warm_end + (end - warm_end) / 2
    first_error = None
    while time.monotonic() < start:
        time.sleep(0.001)
    while True:
        now = time.monotonic()
        if now >= end:
            break
        kind, statement, parameters = pick(rng, operations)
        try:
            connection.request('POST', path, json.dumps(request_body(api, statement, parameters)), headers)
            response = connection.getresponse()
            body = response.read()
            ok = 200 <= response.status < 300 and not json.loads(body).get('errors')
        except (OSError, http.client.HTTPException, ValueError) as exc:
            connection.close()
            ok, body = False, str(exc).encode()
        done = time.monotonic()
        if done <= end and now >= warm_end:
            if ok:
                counts[kind] += 1
                counts['late'] += now >= middle
                latency[bucket(done - now)] += 1
            else:
                counts['errors'] += 1
        if not ok and first_error is None:
            first_error = body[:300].decode(errors='replace')
    connection.close()
    queue.put((tag, counts, first_error, dict(latency)))


def bolt_worker(tag, url, seed, start, warm_end, end, operations):
    """One Bolt client: scripts/overhead-bolt-worker.mjs runs the operation sequence over one connection of the
    Neo4j JavaScript driver (logged in once, one auto-commit transaction per operation) and prints what it counted.
    Its sequence comes from its own seeded generator, the same in every round."""
    config = {'url': url, 'user': 'neo4j', 'password': smoke.PASSWORD, 'seed': seed, 'people': PEOPLE,
              'start': epoch(start), 'warmEnd': epoch(warm_end), 'end': epoch(end), 'operations': operations,
              'bucketsPerMs': LATENCY_BUCKETS_PER_MS}
    completed = subprocess.run(['node', str(BOLT_WORKER), json.dumps(config)], capture_output=True, text=True,
                               timeout=end - time.monotonic() + 120)  # not a wait limit: the window plus a margin
    if completed.returncode != 0:
        return tag, {'read': 0, 'write': 0, 'errors': 1, 'late': 0}, completed.stderr[-300:], {}
    output = json.loads(completed.stdout.strip().splitlines()[-1])
    counts = {key: output[key] for key in ('read', 'write', 'errors', 'late')}
    return tag, counts, output.get('firstError'), {int(key): value for key, value in output['latency'].items()}


# ---------------------------------------------------------------- report

def format_round(index, total, result, experiment):
    described = experiment.describe(result)
    latency = (f"p50 {result['latency_p50']:.2f} ms, p99 {result['latency_p99']:.2f} ms, "
               if result.get('latency_p50') is not None else '')
    return (f"ROUND {index}/{total} {result['configuration']:<8} {result['throughput']:9.1f} ops/s "
            f"(reads {result['reads'] / result['duration']:.1f}/s, writes {result['writes'] / result['duration']:.1f}/s, "
            f"halves {halves(result)}, {latency}"
            f"errors {result['errors']}, " + (f'{described}, ' if described else '')
            + f"load {result['load_before']:.1f}->{result['load_after']:.1f}"
            + (f", scrapes {result['scrapes']}" if result.get('scrapes') is not None else '') + ')'
            + (f"\n  {experiment.describe_profile(result['configuration'], result['profile'])}"
               if result.get('profile') else ''))


def halves(result):
    """Throughput of the measured window's first and second half: a rising second half means a short warm-up."""
    total, late, half = result['reads'] + result['writes'], result['second_half'], result['duration'] / 2
    return f'{(total - late) / half:.0f}/{late / half:.0f}'


def format_summary(results, experiment):
    """The summary lines: per configuration, per comparison against the baseline with the experiment's verdict, the
    profiles merged over the rounds, and the experiment's RESULT line last."""
    by_config, latencies = {}, {}
    for result in results:
        by_config.setdefault(result['configuration'], {})[result['block']] = result['throughput']
        if result.get('latency_p50') is not None:
            latencies.setdefault(result['configuration'], {})[result['block']] = (result['latency_p50'],
                                                                                   result['latency_p99'])
    lines = []
    for name, rounds in by_config.items():
        s = summarize([rounds[b] for b in sorted(rounds)])
        values = ' '.join(f'{rounds[b]:.1f}' for b in sorted(rounds))
        line = (f"CONFIG {name:<8} mean {s['mean']:.1f} ops/s, stdev {s['stdev']:.1f} ({s['cv_percent']:.2f} %), "
                f"range {s['min']:.1f}..{s['max']:.1f}, rounds {values}")
        if name in latencies:
            own = latencies[name]
            line += (f", latency p50 {statistics.fmean(p50 for p50, _ in own.values()):.2f} ms, "
                     f"p99 {statistics.fmean(p99 for _, p99 in own.values()):.2f} ms (means of the rounds)")
        lines.append(line)
    base = by_config.get(experiment.baseline)
    result_lines = []
    for name, rounds in by_config.items():
        if name == experiment.baseline or base is None:
            continue
        blocks = sorted(set(base) & set(rounds))
        pm, plow, phigh = paired_delta([base[b] for b in blocks], [rounds[b] for b in blocks])
        um, ulow, uhigh = unpaired_delta(list(base.values()), list(rounds.values()))
        lines.append(f'DELTA {name} vs {experiment.baseline}: {pm:+.2f} % throughput, paired 95 % CI '
                     f'{interval(plow, phigh)}; means {um:+.2f} %, unpaired 95 % CI {interval(ulow, uhigh)}')
        line = latency_delta(name, experiment.baseline, latencies)
        if line:
            lines.append(line)
        line = experiment.judge(name, plow, phigh)
        if line:
            (result_lines if line.startswith('RESULT') else lines).append(line)
    profiles = {}
    for result in results:
        if result.get('profile'):
            profiles.setdefault(result['configuration'], []).append(result['profile'])
    for name, shares in profiles.items():
        lines.append(experiment.describe_profile(f'{name} (all rounds)', experiment.merge_profiles(shares)))
    return lines + result_lines


def latency_delta(name, baseline, latencies):
    """The LATENCY line of a configuration against the baseline: the change of the median and the 99th percentile
    latency in percent (positive is slower), each from per-block ratios with a paired 95 % interval; None without
    latencies of both."""
    if name not in latencies or baseline not in latencies:
        return None
    blocks = sorted(set(latencies[name]) & set(latencies[baseline]))
    if not blocks:
        return None
    parts = []
    for index, label in ((0, 'p50'), (1, 'p99')):
        mean, low, high = paired_delta([latencies[baseline][b][index] for b in blocks],
                                       [latencies[name][b][index] for b in blocks])
        parts.append(f'{label} {mean:+.2f} %, paired 95 % CI {interval(low, high)}')
    return f'LATENCY {name} vs {baseline}: ' + '; '.join(parts)


# ---------------------------------------------------------------- rounds

def scrape(url, stop, counter):
    """A Prometheus scraper: one GET of the endpoint per second until stopped."""
    while not stop.wait(1.0):
        try:
            with urllib.request.urlopen(url, timeout=10) as response:
                response.read()
            counter['ok'] += 1
        except OSError:
            counter['failed'] += 1


def round_settings(experiment, configuration):
    """The settings a round's server gets: identical memory, and the experiment's settings of the configuration.

    A configuration's Prometheus endpoint is added by the smoke helper, which knows its port.
    """
    return {**MEMORY, **experiment.settings(configuration)}


def foreign_settings(conf_text, prefix, own):
    """Settings of the varied prefix in a neo4j.conf that the round did not set: they would make the
    configurations differ in more than the one setting."""
    return {key: value for key, value in smoke.parse_conf(conf_text).items()
            if key.startswith(prefix) and key not in own}


def start_server(mode, experiment, configuration):
    """A fresh packaged server in the configuration, started and loaded with the data set."""
    settings = round_settings(experiment, configuration)
    server = smoke.Server(mode, None, prometheus=experiment.prometheus(configuration), settings=settings)
    try:
        own = set(settings) | set(smoke.prometheus_settings('', 0) if server.prometheus else ())
        foreign = foreign_settings((server.home / 'conf/neo4j.conf').read_text(), experiment.prefix, own)
        if foreign:
            raise RuntimeError(f'The packaged neo4j.conf sets {experiment.prefix}* settings; '
                               f'the configurations would differ: {foreign}')
        experiment.prepare(configuration, server.home)
        server.start()
        for statement in SETUP:
            server.query(statement)
        return server
    except BaseException:
        server.close()
        raise


def measure(block, servers, args, experiment):
    """Drive every (configuration, server) pair with its own clients over one common window.

    Sequential rounds pass one pair; a duet passes one per configuration, so that whatever else the machine does
    during the window reaches all of them alike.
    """
    ctx = multiprocessing.get_context('spawn')
    queue = ctx.Queue()
    # Node workers take longer to start than Python ones; every client starts at the same instant.
    start = time.monotonic() + (10.0 if args.api == 'bolt' else 2.0)
    warm_end = start + args.warmup
    end = warm_end + args.duration
    processes = [ctx.Process(target=worker, args=(tag, endpoint(server, args.api), args.api, smoke.AUTH,
                                                  args.seed * 1000 + i, start, warm_end, end, queue,
                                                  experiment.operations))
                 for tag, (_, server) in enumerate(servers) for i in range(args.clients)]
    for process in processes:
        process.start()
    recordings = {}
    if args.profile:
        for tag, (configuration, server) in enumerate(servers):
            recordings[tag] = Recording(server, args.profile / f'round-{block}-{configuration}.jfr',
                                        experiment.classify)
            threading.Timer(max(0.0, warm_end - time.monotonic()), recordings[tag].start).start()
    stop, scrapes, scrapers = threading.Event(), {}, []
    for tag, (configuration, server) in enumerate(servers):
        if server.prometheus:
            scrapes[tag] = {'ok': 0, 'failed': 0}
            scrapers.append(threading.Thread(target=scrape, daemon=True, args=(
                f'http://127.0.0.1:{server.prometheus}/metrics', stop, scrapes[tag])))
            scrapers[-1].start()
    load_before = os.getloadavg()[0]
    totals = [{'read': 0, 'write': 0, 'errors': 0, 'late': 0} for _ in servers]
    histograms = [collections.Counter() for _ in servers]
    errors = [[] for _ in servers]
    for _ in processes:
        tag, counts, first_error, latency = queue.get(timeout=args.warmup + args.duration + 120)
        for key in totals[tag]:
            totals[tag][key] += counts[key]
        histograms[tag].update(latency)
        if first_error:
            errors[tag].append(first_error)
    for process in processes:
        process.join()
    load_after = os.getloadavg()[0]
    stop.set()
    for scraper in scrapers:
        scraper.join()
    results = []
    for tag, (configuration, server) in enumerate(servers):
        profile = recordings[tag].stop() if tag in recordings else None
        observed = experiment.observe(configuration, server)
        if errors[tag]:
            print(f'WARN {configuration}: first error: {errors[tag][0]}', flush=True)
        total = totals[tag]
        results.append({
            'block': block, 'configuration': configuration,
            'throughput': (total['read'] + total['write']) / args.duration,
            'reads': total['read'], 'writes': total['write'], 'errors': total['errors'], 'second_half': total['late'],
            'duration': args.duration, 'latency_p50': percentile(histograms[tag], 0.50),
            'latency_p95': percentile(histograms[tag], 0.95), 'latency_p99': percentile(histograms[tag], 0.99),
            **observed, 'load_before': load_before, 'load_after': load_after,
            'scrapes': scrapes[tag]['ok'] if tag in scrapes else None,
            'scrape_failures': scrapes[tag]['failed'] if tag in scrapes else None, 'profile': profile})
    return results


def endpoint(server, api):
    """Where a round's clients connect: the HTTP server, or the Bolt connector for the Bolt worker."""
    return f'bolt://127.0.0.1:{server.bolt}' if api == 'bolt' else server.url


def run_block(mode, block, configurations, args, experiment):
    """One block: the configurations one after another on fresh servers, or with --duet side by side."""
    results = []
    if args.duet:
        servers = []
        try:
            for configuration in configurations:
                servers.append((configuration, start_server(mode, experiment, configuration)))
            results.extend(measure(block, servers, args, experiment))
        finally:
            for _, server in servers:
                discard(server, args)
    else:
        for configuration in configurations:
            server = start_server(mode, experiment, configuration)
            try:
                results.extend(measure(block, [(configuration, server)], args, experiment))
            finally:
                discard(server, args)
    return results


def discard(server, args):
    server.close()
    if not args.keep:
        shutil.rmtree(server.work, ignore_errors=True)


class Recording:
    """A JFR recording (profile settings) of the server JVM over the measured window, classified by the experiment."""

    def __init__(self, server, path, classify):
        self.path = path.resolve()
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self.classify = classify
        listing = subprocess.run(['jcmd', '-l'], capture_output=True, text=True, check=True).stdout
        pids = [line.split()[0] for line in listing.splitlines() if f'--home-dir={server.home}' in line]
        if len(pids) != 1:
            raise RuntimeError(f'Expected one server JVM for {server.home}: {listing}')
        self.pid = pids[0]

    def start(self):
        subprocess.run(['jcmd', self.pid, 'JFR.configure', f'stackdepth={STACK_DEPTH}'], check=True, capture_output=True)
        subprocess.run(['jcmd', self.pid, 'JFR.start', 'name=overhead', 'settings=profile'],
                       check=True, capture_output=True)

    def stop(self):
        subprocess.run(['jcmd', self.pid, 'JFR.stop', 'name=overhead', f'filename={self.path}'],
                       check=True, capture_output=True)
        text = subprocess.run(['jfr', 'print', '--events', 'jdk.ExecutionSample', '--stack-depth', str(STACK_DEPTH),
                               str(self.path)], capture_output=True, text=True, check=True).stdout
        return self.classify(jfr_stacks(text))


def jfr_stacks(text):
    """The stack traces (top frame first, as method names) of the jdk.ExecutionSample events `jfr print` wrote."""
    stacks, frames, inside = [], None, False
    for line in text.splitlines():
        stripped = line.strip()
        if stripped.startswith('jdk.ExecutionSample'):
            inside = True
        elif inside and stripped == 'stackTrace = [':
            frames = []
        elif frames is not None and stripped == ']':
            stacks.append(frames)
            frames, inside = None, False
        elif frames is not None and stripped and stripped != '...':
            frames.append(stripped.split('(', 1)[0])
    return stacks


# ---------------------------------------------------------------- command line and run

def environment():
    def output(*command):
        try:
            result = subprocess.run(command, capture_output=True, text=True, timeout=30)
            return (result.stdout + result.stderr).strip()
        except OSError:
            return 'unknown'
    java = Path(os.environ['JAVA_HOME'], 'bin/java') if 'JAVA_HOME' in os.environ else 'java'
    cpu = output('sysctl', '-n', 'machdep.cpu.brand_string') if platform.system() == 'Darwin' else platform.processor()
    memory = output('sysctl', '-n', 'hw.memsize') if platform.system() == 'Darwin' else ''
    return {
        'commit': output('git', '-C', str(smoke.ROOT), 'rev-parse', '--short', 'HEAD'),
        'dirty': bool(output('git', '-C', str(smoke.ROOT), 'status', '--porcelain', '--untracked-files=no')),
        'platform': platform.platform(),
        'cpu': cpu,
        'cores': os.cpu_count(),
        'memory_gib': round(int(memory) / 2 ** 30) if memory.isdigit() else None,
        'java': output(str(java), '-version').splitlines()[0] if output(str(java), '-version') else 'unknown',
        'load_average': os.getloadavg(),
    }


def argument_parser(description, module):
    """The options every overhead script shares, naming the module in the --profile help; a script adds its own
    (metrics: --worst-case)."""
    parser = argparse.ArgumentParser(description=description)
    parser.add_argument('mode', nargs='?', default='distribution', choices=['distribution', 'plugin'],
                        help='packaged form: the distribution archive (default) or the plugin JAR in stock Neo4j')
    parser.add_argument('--rounds', type=int, default=3, help='rounds per configuration (default 3)')
    parser.add_argument('--warmup', type=float, default=20, help='seconds of warm-up per round (default 20)')
    parser.add_argument('--duration', type=float, default=60, help='measured seconds per round (default 60)')
    parser.add_argument('--clients', type=int, default=16, help='concurrent client processes per server (default 16)')
    parser.add_argument('--api', choices=['query', 'tx', 'bolt'], default='query',
                        help='HTTP Query API (default, served over a local Bolt connection), the tx endpoint, or Bolt '
                             'through the Node driver (one login per client, one auto-commit transaction per '
                             'operation; needs node and browser/node_modules)')
    parser.add_argument('--duet', action='store_true',
                        help='run the configurations of a block side by side, each server with its own clients, '
                             'instead of one after another (duet benchmarking: interference reaches both alike)')
    parser.add_argument('--seed', type=int, default=25, help='seed of the operation sequences (default 25)')
    parser.add_argument('--output', type=Path, help='write the environment and every round as JSON')
    parser.add_argument('--profile', type=Path, metavar='DIR',
                        help='record the server with JFR over each measured window into DIR and report the share of '
                             f'CPU samples in {module} code (JFR costs throughput itself: a profiling run attributes, '
                             'it does not measure the budget)')
    parser.add_argument('--keep', action='store_true', help='keep each round\'s server directory under .build')
    return parser


def run(experiment, configurations, args):
    """Measure the configurations in alternating blocks (or duets), printing every round and the summary, and write
    the JSON output after every block when asked."""
    env = environment()
    print(f"ENV commit {env['commit']}{' (dirty)' if env['dirty'] else ''}, {env['platform']}, {env['cpu']}, "
          f"{env['cores']} cores, {env['memory_gib']} GiB, {env['java']}, "
          f"load {' '.join(f'{x:.1f}' for x in env['load_average'])}", flush=True)
    for name in configurations:
        print(f'CONFIGURATION {name}: {experiment.configurations[name]}', flush=True)
    print(f"PLAN {args.mode}, api {args.api}, {args.clients} clients per server, warm-up {args.warmup:g} s, "
          f"measure {args.duration:g} s, {args.rounds} {'duet ' if args.duet else ''}rounds of "
          + ', '.join(configurations), flush=True)
    order = schedule(configurations, args.rounds)
    blocks = {}
    for block, configuration in order:
        blocks.setdefault(block, []).append(configuration)
    results = []
    for block, names in blocks.items():
        for result in run_block(args.mode, block, names, args, experiment):
            results.append(result)
            print(format_round(len(results), len(order), result, experiment), flush=True)
        if args.output:
            args.output.write_text(json.dumps({'environment': env, 'arguments': {k: str(v) for k, v in vars(args).items()},
                                               'rounds': results}, indent=2) + '\n')
    for line in format_summary(results, experiment):
        print(line, flush=True)
    if any(r['errors'] for r in results):
        print('WARN some requests failed; see the WARN lines above', flush=True)
