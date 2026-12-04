# Performance testing suite

The `.perf/` suite compares SMTP acceptance and mailbox delivery for Robin,
Postfix, Haraka, and Stalwart with several storage backends. These are isolated
test configurations, not production deployments.

**Use an isolated host.** The test configurations contain public sample
credentials and can publish services on host interfaces. Restrict network access
to the test hosts; never expose these services to the internet.

## Interpreting measurements

The workload sends small, single-recipient text messages without SMTP
authentication or TLS. It is not representative of every production workload,
and the configurations differ in storage and functionality.

SMTP throughput measures message acceptance during the measurement window,
which can precede delivery for queued paths. The verified rate is a conservative
batch-rate lower bound that includes delivery, any queue drain, and mailbox
verification. SMTP response times include any network latency between the
generator and the system under test.

Use the same workload, settings, and hosts for comparisons, with multiple
repetitions. Review the recorded CPU steal, generator utilization, delivery
counts, and failed trials; shared-host noise and differences in delivery paths
can make small differences inconclusive.

## Sustained benchmark runner

The automated runner is `.perf/.shared/benchmark.py`. Its 15 configurations are
defined in `.perf/.shared/matrix.json`; list their IDs with:

```bash
python3 .perf/.shared/benchmark.py list
```

Use idle, disposable Ubuntu hosts. The SUT needs Docker Compose v2, Docker's
systemd cgroup driver and cgroup v2, and Python 3. Install Java 21 and JMeter
5.6.3 on the host running the load generator. The runner uses `mpstat`,
`iostat`, and `pidstat` from `sysstat`, `vmstat`, `taskset`, `lscpu`, `lsblk`,
`findmnt`, and `dpkg-query`. The user running it needs access to Docker and the
campaign state directory. On Windows, create the snapshot from WSL; the runner
uses Linux-specific APIs.

### Package the source

From the repository checkout:

```bash
python3 .perf/.shared/benchmark.py pack --output /tmp/robin-perf-source.tar.gz
```

Copy the archive to the system-under-test (SUT) host and extract it into a new
release directory. The archive contains `perf-source.json` with the base commit,
working-tree status, and hashes of the packaged inputs. Tracked or staged
build inputs use their working-tree contents, so inspect the snapshot before
sharing it. `.dockerignore` is the exception: the runner packages its committed
`HEAD` version and warns if the local or staged file differs or is missing.
A staged `.dockerignore` with no committed version is rejected.

### Configure and run

This example runs two configurations on one host. Replace the CPU sets with
sets available on that host; SUT and load sets must be disjoint and keep all
SMT siblings together.

```json
{
  "configs": ["robin-bare", "stalwart-bare"],
  "state": "/tmp/robin-perf/campaign-001",
  "sut_cpus": "2-3",
  "load_cpus": "0-1",
  "repetitions": 5,
  "seed": 42,
  "threads": 20,
  "ramp": 10,
  "warmup": 120,
  "duration": 300,
  "exclude_seconds": 30,
  "cooldown": 30,
  "drain_timeout": 1800,
  "minimum_window_fraction": 0.9,
  "max_steal_percent": 1.0,
  "max_load_busy_percent": 85.0
}
```

Save this as `/tmp/robin-perf-settings.json`, then, on the SUT:

```bash
mkdir "$HOME/robin-perf-release" &&
tar -xzf /tmp/robin-perf-source.tar.gz -C "$HOME/robin-perf-release" &&
cd "$HOME/robin-perf-release" &&
python3 .perf/.shared/benchmark.py prepare --settings /tmp/robin-perf-settings.json &&
python3 .perf/.shared/benchmark.py run --settings /tmp/robin-perf-settings.json
```

Preparation builds or pulls images and records immutable image IDs. It refuses
to run alongside other Docker containers or reuse a prepared state directory.
Use a new state directory if preparation fails or settings change. A run
requires the same settings, source manifest, and JMeter JVM settings used for
preparation; it randomizes the selected configurations within each repetition.

The runner creates isolated `rperf-<configuration>` Compose projects and
refuses to reuse existing project containers, networks, or volumes. It removes
its project and volumes after each trial. Do not use it against production
data. If interrupted, inspect any remaining benchmark resources before
removing them.

Results are written under `state/results/<UTC timestamp>/`, including the
schedule, host details, container and CPU telemetry, JMeter samples, delivery
verification, logs, and `summary.json`. `COMPLETE.json` is written only after
the whole scheduled run succeeds. Inspect artifacts before publishing them:
they can include local paths, configuration, and container environment values.
Keep failed trials and their logs when assessing validity.

### Separate load generator

For two-host tests, run the same source release on both hosts and add a
`generator` object to the settings:

```json
{
  "generator": {
    "address": "10.0.0.3",
    "smtp_host": "10.0.0.2",
    "user": "benchmark",
    "home": "/opt/robin-perf",
    "key": "/etc/robin-perf/generator-key",
    "known_hosts": "/etc/robin-perf/known_hosts"
  }
}
```

`address` is the generator's private address and `smtp_host` is the SUT's;
they must be distinct private addresses. Extract the same archive on the
generator at `/opt/robin-perf/current` and make
`/var/lib/robin-perf-generator` writable by the SSH user. Install JMeter,
Java, Python, `sysstat`, and the host-inspection utilities there too. Configure
key-based SSH from the SUT to the generator with verified host keys; `key` and
`known_hosts` are paths on the SUT. The runner checks that the two source
manifests match and that the generator is idle. Set `load_cpus` for the
generator and `sut_cpus` for the SUT; these sets may overlap numerically
because they refer to different hosts. Choose available generator CPUs and keep
their SMT siblings together; in two-host mode the runner checks CPU topology
only on the SUT. Restrict SMTP port 2525 to the generator's private address and
keep the other published services private.

## Fixed-count tests and utilities

The interactive `.perf/.shared/run-test.sh` runs a fixed number of messages and
produces a JMeter HTML report. It requires the `docker-compose` command and
reuses existing mailbox state, checking delivery against the baseline. Its
results are not directly comparable to the sustained runner.

```bash
docker build -t robin-robin-mta:latest .
cd .perf/robin-dovecot
../.shared/run-test.sh -t 20 -l 50
# Stop the first stack when prompted, then select another compose file:
COMPOSE_FILE=docker-compose.postfix.yaml ../.shared/run-test.sh -t 20 -l 50
```

`.perf/.scripts/test-smtp.py` sends a single message,
`.perf/.scripts/imap-tool.py` inspects IMAP mailboxes, and
`.perf/.scripts/analyze-flamegraph.py` summarizes async-profiler output. The
benchmark recipient pool and message workload are defined in
`.perf/.shared/benchmark-users.csv` and `benchmark-workload.csv`.
