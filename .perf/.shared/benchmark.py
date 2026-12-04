#!/usr/bin/env python3
"""Isolated, fail-closed SMTP benchmark orchestration (Python stdlib).

The runner always executes on the system-under-test (SUT) host. JMeter runs either
on CPUs reserved on the same host, or on a separate generator host over SSH.
"""

import argparse
import collections
import contextlib
import csv
import datetime
import fcntl
import hashlib
import imaplib
import io
import ipaddress
import json
import math
import os
from pathlib import Path
import random
import re
import shlex
import shutil
import socket
import statistics
import subprocess
import sys
import tarfile
import time
import urllib.request

SHARED = Path(__file__).resolve().parent
ROOT = SHARED.parent.parent
MATRIX = json.loads((SHARED / "matrix.json").read_text())
GENERATOR_STATE = "/var/lib/robin-perf-generator"
GENERATOR_ENV = ("HEAP", "JVM_ARGS", "JAVA_HOME", "LC_ALL")


def command(args, **kwargs):
    return subprocess.check_output(
        [str(arg) for arg in args], text=True, timeout=kwargs.pop("timeout", 300), **kwargs
    ).strip()


def ssh_args(generator):
    return [
        "ssh", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes",
        "-o", f"UserKnownHostsFile={generator['known_hosts']}", "-o", "ServerAliveInterval=15",
        "-i", generator["key"], "--", f"{generator['user']}@{generator['address']}",
    ]


def remote_command(generator, args, **kwargs):
    return command([*ssh_args(generator), shlex.join(str(arg) for arg in args)], **kwargs)


def load_command(settings, args, **kwargs):
    """Run a command on the host that runs JMeter."""
    generator = settings.get("generator")
    return remote_command(generator, args, **kwargs) if generator else command(args, **kwargs)


def smtp_host(settings):
    return (settings.get("generator") or {}).get("smtp_host", "127.0.0.1")


def validate_generator(generator):
    required = {"address", "user", "smtp_host", "home", "key", "known_hosts"}
    if set(generator) != required:
        raise ValueError(f"Generator settings require exactly {sorted(required)}")
    addresses = [ipaddress.ip_address(generator[key]) for key in ("address", "smtp_host")]
    if addresses[0] == addresses[1] or not all(
            address.is_private and not address.is_loopback for address in addresses):
        raise ValueError("Generator and SMTP addresses must be distinct private (VPC) addresses")
    if generator["home"] != "/opt/robin-perf" or not re.fullmatch(r"[a-z_][a-z0-9_-]*", generator["user"]):
        raise ValueError("Invalid generator home or user")
    if not all(generator[key].startswith("/") for key in ("key", "known_hosts")):
        raise ValueError("Generator SSH key and known_hosts paths must be absolute")


def check_generator(settings):
    """Require the generator to be idle and to hold the same harness release."""
    generator = settings["generator"]
    release = json.loads(remote_command(generator, ["cat", f"{generator['home']}/current/perf-source.json"]))
    if release != json.loads((ROOT / "perf-source.json").read_text()):
        raise ValueError("Generator source release differs from the SUT release; redeploy both hosts")
    if remote_command(generator, ["sh", "-c", "pgrep -f '[A]pacheJMeter' || true"]):
        raise ValueError("JMeter is already running on the generator")


def save(path, value):
    path.write_text(json.dumps(value, indent=2) + "\n")


def cpu_set(value):
    cpus = set()
    for part in value.split(","):
        bounds = [int(item) for item in part.split("-")]
        if len(bounds) == 1:
            cpus.add(bounds[0])
        elif len(bounds) == 2 and bounds[0] <= bounds[1]:
            cpus.update(range(bounds[0], bounds[1] + 1))
        else:
            raise ValueError(f"Invalid CPU set: {value}")
    if not cpus or min(cpus) < 0:
        raise ValueError(f"Invalid CPU set: {value}")
    return cpus


def validate_cpu_topology(sut, load):
    for cpu in sut | load:
        path = Path(f"/sys/devices/system/cpu/cpu{cpu}/topology/thread_siblings_list")
        try:
            siblings = cpu_set(path.read_text().strip())
        except OSError as error:
            raise ValueError(f"Cannot verify SMT siblings for CPU {cpu}: {error}") from error
        if not (siblings <= sut or siblings <= load):
            raise ValueError(
                f"CPU sibling group {sorted(siblings)} is split across or outside "
                "the SUT/load sets; choose CPU sets that keep each group together"
            )


def validate(settings):
    sut, load = cpu_set(settings["sut_cpus"]), cpu_set(settings["load_cpus"])
    generator = settings.get("generator")
    if generator:
        # load_cpus are the generator's CPUs; the stack may use every local CPU.
        validate_generator(generator)
        if not sut <= os.sched_getaffinity(0):
            raise ValueError("SUT CPU set must be available")
        validate_cpu_topology(sut, set())
    else:
        if sut & load or not (sut | load) <= os.sched_getaffinity(0):
            raise ValueError("SUT/load CPU sets must be disjoint and available")
        validate_cpu_topology(sut, load)
    for key in ("repetitions", "duration", "warmup", "threads", "drain_timeout"):
        if settings[key] <= 0:
            raise ValueError(f"{key} must be positive")
    if not 0 <= settings["ramp"] <= settings["exclude_seconds"] < settings["duration"]:
        raise ValueError("Require 0 <= ramp <= exclude_seconds < duration")
    if settings["warmup"] <= settings["ramp"]:
        raise ValueError("Warm-up must exceed ramp time")
    if settings["cooldown"] < 0:
        raise ValueError("cooldown must be non-negative")
    if not 0 < settings["minimum_window_fraction"] <= 1:
        raise ValueError("minimum_window_fraction must be in (0, 1]")
    if not 0 <= settings["max_steal_percent"] <= 100 or not 0 < settings["max_load_busy_percent"] <= 100:
        raise ValueError("Invalid CPU quality thresholds")
    if not set(settings["configs"]) <= {case["id"] for case in MATRIX}:
        raise ValueError("Unknown configuration ID")
    if not settings["configs"] or len(set(settings["configs"])) != len(settings["configs"]):
        raise ValueError("Select at least one configuration, without duplicates")


def compose(path, *args):
    return command(["docker", "compose", "-f", path, *args], timeout=1800)


def require_empty_project(project):
    label = f"label=com.docker.compose.project={project}"
    for kind, args in (
            ("containers", ["docker", "ps", "-aq", "--filter", label]),
            ("volumes", ["docker", "volume", "ls", "-q", "--filter", label]),
            ("networks", ["docker", "network", "ls", "-q", "--filter", label])):
        if command(args):
            raise ValueError(f"Benchmark project {project} has existing {kind}; inspect them before running")


def isolated_config(config, case, settings):
    config["name"] = f"rperf-{case['id']}"
    for kind in ("volumes", "networks"):
        for resource in config.get(kind, {}).values():
            if resource.get("external"):
                raise ValueError("Benchmark resources must not be external")
            resource.pop("name", None)
    for name, service in config["services"].items():
        service.pop("container_name", None)
        service["cpuset"] = settings["sut_cpus"]
        service["cgroup_parent"] = "robin-perf.slice"
        service["ulimits"] = {"nofile": {"soft": 65536, "hard": 65536}}
        service["logging"] = {
            "driver": "local", "options": {"max-size": "20m", "max-file": "3"}
        }
        for port in service.get("ports", []):
            # Only SMTP is reachable from a separate generator, and only on the private VPC address.
            port["host_ip"] = smtp_host(settings) if str(port.get("published")) == "2525" else "127.0.0.1"
        for network in service.get("networks", {}).values():
            if network and network.get("ipv4_address"):
                raise ValueError("Static container IPs are not supported")
        # Avoid periodic extra JVM launches competing with Robin during measurement.
        if name in ("robin", "robin-lda"):
            service["healthcheck"] = {"disable": True}
        if "postfix" in name or name == "stalwart":
            target = "/opt/stalwart/queue" if name == "stalwart" else "/var/spool/postfix"
            volume = "benchmark-stalwart-spool" if name == "stalwart" else "benchmark-postfix-spool"
            mounts = service.setdefault("volumes", [])
            if not any(item["target"] == target for item in mounts):
                config.setdefault("volumes", {})[volume] = {}
                mounts.append({
                    "type": "volume", "source": volume, "target": target
                })
    return config


def check_queue_contract(config, case):
    if not case["id"].startswith("robin-"):
        return
    service = config["services"]["robin-lda" if "lda" in case["id"] else "robin"]
    mounts = {mount["target"]: Path(mount["source"])
              for mount in service["volumes"] if mount["type"] == "bind"}
    queue = mounts.get("/usr/local/robin/cfg/queue.json5")
    if queue is None:
        queue = mounts["/usr/local/robin/cfg"] / "queue.json5"
    match = re.search(r"^\s*enabled:\s*(true|false)\b", queue.read_text(), re.MULTILINE)
    if not match or (match[1] == "true") != case.get("robin_queue", False):
        raise ValueError(f"{case['id']}: queue enablement does not match the declared measurement path")


def prepare(settings, state):
    docker = json.loads(command(["docker", "info", "--format", "{{json .}}"]))
    if docker["CgroupDriver"] != "systemd" or docker["CgroupVersion"] != "2":
        raise ValueError("The resource budget requires Docker's systemd cgroup driver and cgroup v2")
    if command(["docker", "ps", "-q"]):
        raise ValueError("Preparation requires an idle dedicated Docker host")
    prepared = state / "prepared"
    if prepared.exists():
        raise ValueError("Prepared images already exist; use a new perf_state for a new campaign")
    prepared.mkdir(parents=True)
    command(["docker", "build", "-t", "robin-robin-mta:latest", ROOT], timeout=3600)
    # Resolve each external tag only once; never pull or build during measurements.
    pulled = set()
    for case in MATRIX:
        if case["id"] not in settings["configs"]:
            continue
        directory = prepared / case["id"]
        directory.mkdir()
        source = ROOT / ".perf" / case["directory"] / case["compose"]
        config = json.loads(command([
            "docker", "compose", "-p", f"rperf-{case['id']}", "-f", source,
            "config", "--format", "json"
        ]))
        config = isolated_config(config, case, settings)
        check_queue_contract(config, case)
        for service in config["services"].values():
            image = service.get("image")
            if image and "build" not in service and image != "robin-robin-mta:latest" and image not in pulled:
                command(["docker", "pull", image], timeout=1800)
                pulled.add(image)
        path = directory / "compose.json"
        save(path, config)
        compose(path, "build")
        images = {}
        for name, service in config["services"].items():
            image = service.get("image", f"{config['name']}-{name}")
            info = json.loads(command(["docker", "image", "inspect", image]))[0]
            images[name] = {key: info[key] for key in ("Id", "RepoDigests", "Created", "Architecture")}
            service["image"] = info["Id"]
            service.pop("build", None)
            service["pull_policy"] = "never"
            for index, mount in enumerate(service.get("volumes", [])):
                if mount["type"] == "bind":
                    origin = Path(mount["source"])
                    target = directory / "binds" / name / str(index)
                    target.parent.mkdir(parents=True, exist_ok=True)
                    if origin.is_dir():
                        shutil.copytree(origin, target)
                    else:
                        shutil.copy2(origin, target)
                    mount["source"] = str(target)
        save(path, config)
        save(directory / "images.json", images)
    # Preload the read-only MailDir verifier too.
    command(["docker", "pull", "alpine:3.23"], timeout=1800)
    verifier = command(["docker", "image", "inspect", "--format", "{{.Id}}", "alpine:3.23"])
    if settings.get("generator"):
        check_generator(settings)
    save(prepared / "campaign.json", {
        "settings": settings, "verifier_image": verifier,
        "source": json.loads((ROOT / "perf-source.json").read_text()),
        "docker": command(["docker", "version"]), "compose": command(["docker", "compose", "version"]),
        "jmeter": load_command(settings, ["jmeter", "--version"]),
        "heap": os.environ.get("HEAP"), "jvm_args": os.environ.get("JVM_ARGS"),
    })


def http_json(url):
    with urllib.request.urlopen(url, timeout=10) as response:
        return json.load(response)


def container(path, service):
    result = compose(path, "ps", "-q", service)
    if not result or "\n" in result:
        raise ValueError(f"Expected one running {service} container, got {result!r}")
    return result


def mailbox_counts(case, path, users, verifier):
    if case["backend"] == "imap":
        result = {}
        for email, password in users.items():
            with imaplib.IMAP4("127.0.0.1", 2143, timeout=10) as client:
                client.login(email, password)
                status, messages = client.select("INBOX", readonly=True)
                if status != "OK":
                    raise ValueError(f"Cannot select INBOX for {email}: {messages}")
                result[email] = int(messages[0])
        return result
    if case["backend"] == "rocksdb":
        result = {}
        for email in users:
            user, domain = email.split("@")
            payload = http_json(
                f"http://127.0.0.1:28090/store-rocksdb/{domain}/{user}/folders/Inbox/properties"
            )
            result[email] = int(payload["total"])
        return result
    target = container(path, case["service"])
    if case["backend"] == "dovecot":
        result = {}
        for email in users:
            output = command(["docker", "exec", target, "doveadm", "mailbox", "status",
                              "-u", email, "messages", "INBOX"])
            match = re.search(r"\bmessages=(\d+)\b", output)
            if not match:
                raise ValueError(f"Invalid doveadm response for {email}: {output}")
            result[email] = int(match[1])
        return result
    script = """
set -eu
while read -r email; do
    dir="/usr/local/robin/store/robin/${email#*@}/${email%@*}/new"
    if [ -d "$dir" ]; then count=$(find "$dir" -type f | wc -l); else count=0; fi
    printf '%s,%s\\n' "$email" "$count"
done
"""
    output = command([
        "docker", "run", "--rm", "-i", "--network", "none", "--read-only",
        "--cpuset-cpus", os.environ["PERF_LOAD_CPUS"],
        "--volumes-from", f"{target}:ro", verifier, "sh", "-c", script
    ], input="\n".join(users) + "\n")
    result = {email: int(count) for email, count in csv.reader(output.splitlines())}
    if set(result) != set(users):
        raise ValueError("MailDir verifier returned incomplete recipient counts")
    return result


def queue_empty(case, path):
    if case.get("robin_queue"):
        queue = http_json("http://127.0.0.1:28080/health")["queue"]
        return all(queue[key] == 0 for key in ("size", "ready", "claimed", "dead"))
    if case["id"].startswith("postfix-"):
        service = "postfix-dovecot-lda" if "lda" in case["id"] else "postfix"
        return not command(["docker", "exec", container(path, service), "postqueue", "-j"])
    # Haraka's queue plugins deliver inline. For Stalwart, exact mailbox counts
    # are the completion criterion; this is NOT an assertion about its queue API.
    return True


def wait_delivery(case, path, users, verifier, expected, timeout, drain_stats=None):
    started = time.monotonic()
    deadline = started + timeout
    next_report = started + 30
    first_check = True
    while True:
        actual = mailbox_counts(case, path, users, verifier)
        if any(actual[email] > expected[email] for email in users):
            raise ValueError(f"Duplicate/unexpected deliveries: expected {expected}, got {actual}")
        now = time.monotonic()
        if first_check:
            pending = sum(expected[email] - actual[email] for email in users)
            print(f"Delivery drain started: {pending} mailbox messages pending "
                  f"({sum(actual.values())}/{sum(expected.values())} counts)", flush=True)
            if drain_stats is not None:
                drain_stats["mailbox_pending_at_drain_start"] = pending
            first_check = False
        if actual == expected and queue_empty(case, path):
            elapsed = now - started
            print(f"Delivery verified after {elapsed:.1f}s; mailbox backlog is empty "
                  f"({sum(actual.values())}/{sum(expected.values())} counts)", flush=True)
            if drain_stats is not None:
                drain_stats["delivery_drain_seconds"] = elapsed
            return actual
        if now >= deadline:
            raise TimeoutError(f"Delivery/queue drain timed out: expected {expected}, got {actual}")
        if now >= next_report:
            print(f"Waiting for delivery ({now - started:.0f}s): "
                  f"{sum(actual.values())}/{sum(expected.values())} messages", flush=True)
            next_report = now + 30
        time.sleep(2)


def percentile(values, fraction):
    return sorted(values)[max(0, math.ceil(len(values) * fraction) - 1)]


def analyze(jtl, exclude_seconds, expected_seconds, minimum_fraction):
    with jtl.open(newline="") as stream:
        rows = list(csv.DictReader(stream))
    if not rows:
        raise ValueError("JMeter returned no samples")
    if any(row["success"] != "true" for row in rows):
        raise ValueError("SMTP failures in JTL; run is invalid (see raw results)")
    recipients = collections.Counter(row["RCPT_TO"] for row in rows)
    start = min(int(row["timeStamp"]) for row in rows)
    window_start = start + exclude_seconds * 1000
    window_end = start + expected_seconds * 1000
    window = [row for row in rows if int(row["timeStamp"]) >= window_start
              and int(row["timeStamp"]) + int(row["elapsed"]) <= window_end]
    if not window:
        raise ValueError("No complete samples in the steady-state measurement window")
    seconds = expected_seconds - exclude_seconds
    bucket_ms = 10_000
    bucket_count = math.ceil(seconds * 1000 / bucket_ms)
    covered_buckets = set()
    for row in window:
        sample_start = max(int(row["timeStamp"]), window_start)
        sample_end = min(int(row["timeStamp"]) + int(row["elapsed"]), window_end)
        first = max(0, (sample_start - window_start) // bucket_ms)
        last = min(bucket_count - 1, (sample_end - 1 - window_start) // bucket_ms)
        if last >= first:
            covered_buckets.update(range(first, last + 1))
    if len(covered_buckets) < math.ceil(bucket_count * minimum_fraction):
        raise ValueError("Measurement window too short; increase duration or inspect stalls")
    latency = [int(row["elapsed"]) for row in window]
    return {
        "samples_total": len(rows), "samples_measured": len(window),
        "smtp_messages_per_second": len(window) / seconds,
        "mean_ms": statistics.fmean(latency), "p50_ms": percentile(latency, .50),
        "p95_ms": percentile(latency, .95), "p99_ms": percentile(latency, .99),
        "window_seconds": seconds, "recipients": dict(recipients),
        "window_buckets_covered": len(covered_buckets), "window_buckets_total": bucket_count,
    }


@contextlib.contextmanager
def telemetry(directory, generator=None, limit=None):
    collectors = [
        ("mpstat", ["mpstat", "-P", "ALL", "1"]),
        ("iostat", ["iostat", "-xz", "1"]),
        ("vmstat", ["vmstat", "-t", "1"]),
        ("pidstat", ["pidstat", "-dur", "1"]),
    ]
    if generator:
        # Bounded remotely so a lost SSH client cannot leave a collector running.
        collectors.append(("generator-mpstat", [
            *ssh_args(generator), shlex.join(["timeout", str(limit), "mpstat", "-P", "ALL", "1"])
        ]))
    processes = []
    with contextlib.ExitStack() as stack:
        for name, args in collectors:
            log = stack.enter_context((directory / f"{name}.log").open("w"))
            processes.append(subprocess.Popen(args, stdout=log, stderr=subprocess.STDOUT))
        try:
            yield
            if any(process.poll() is not None for process in processes):
                raise RuntimeError("A telemetry collector stopped unexpectedly")
        finally:
            for process in processes:
                if process.poll() is None:
                    process.terminate()
                process.wait(timeout=10)


def jmeter_args(settings, shared, jtl, log, seconds):
    return [
        "taskset", "-c", settings["load_cpus"], "jmeter", "-n",
        "-t", f"{shared}/performance-test.jmx", "-l", jtl, "-j", log,
        f"-Jthreads={settings['threads']}", "-Jloops=-1", "-Jscheduled=true",
        f"-JdurationSeconds={seconds}", f"-JrampSeconds={settings['ramp']}",
        f"-JsmtpHost={smtp_host(settings)}", f"-JworkloadCsv={shared}/benchmark-workload.csv",
        "-Jsample_variables=RCPT_TO", "-Jjmeter.save.saveservice.output_format=csv",
        "-Jjmeter.save.saveservice.timestamp_format=ms",
        "-Jjmeter.save.saveservice.print_field_names=true",
    ]


def run_jmeter(settings, directory, seconds):
    """Run one JMeter phase, leaving samples.jtl and jmeter.log in directory."""
    timeout = seconds + settings["drain_timeout"]
    generator = settings.get("generator")
    with (directory / "console.log").open("w") as log:
        if not generator:
            subprocess.run(
                [str(arg) for arg in jmeter_args(
                    settings, SHARED, directory / "samples.jtl", directory / "jmeter.log", seconds)],
                stdout=log, stderr=subprocess.STDOUT, check=True, timeout=timeout)
            return
        work = remote_command(generator, ["mktemp", "-d", f"{GENERATOR_STATE}/trial.XXXXXXXX"])
        if not re.fullmatch(re.escape(GENERATOR_STATE) + r"/trial\.[A-Za-z0-9]{8}", work):
            raise ValueError(f"Unexpected generator work directory: {work!r}")
        try:
            environment = [f"{key}={os.environ[key]}" for key in GENERATOR_ENV if key in os.environ]
            args = ["timeout", str(timeout), "env", *environment, *jmeter_args(
                settings, f"{generator['home']}/current/.perf/.shared",
                f"{work}/samples.jtl", f"{work}/jmeter.log", seconds)]
            subprocess.run([*ssh_args(generator), shlex.join(str(arg) for arg in args)],
                           stdout=log, stderr=subprocess.STDOUT, check=True, timeout=timeout)
            for name in ("samples.jtl", "jmeter.log"):
                with (directory / name).open("w") as stream:
                    subprocess.run([*ssh_args(generator), shlex.join(["cat", f"{work}/{name}"])],
                                   stdout=stream, check=True, timeout=600)
        finally:
            remote_command(generator, ["rm", "-rf", "--", work])


def sample(case, path, directory, seconds, settings, users, verifier, measured):
    directory.mkdir()
    phase = "measurement" if measured else "warm-up"
    print(f"Starting {phase}: {seconds}s", flush=True)
    baseline = mailbox_counts(case, path, users, verifier)
    if not queue_empty(case, path):
        raise ValueError("Queue not empty before sampling; refusing to discard pending work")
    jtl = directory / "samples.jtl"
    generator = settings.get("generator")
    started = time.monotonic()
    before = load_cpu_times(settings), cpu_times()
    with telemetry(directory, generator, seconds + settings["drain_timeout"]):
        run_jmeter(settings, directory, seconds)
    quality = cpu_quality((before[0], load_cpu_times(settings)), (before[1], cpu_times()), settings)
    save(directory / "cpu-quality.json", quality)
    if (quality["load_busy_max_percent"] > settings["max_load_busy_percent"]
            or quality["relevant_steal_max_percent"] > settings["max_steal_percent"]):
        raise ValueError("CPU noise/load-generator saturation exceeded campaign thresholds; inspect cpu-quality.json")
    stats = analyze(jtl, settings["exclude_seconds"] if measured else settings["ramp"],
                    seconds, settings["minimum_window_fraction"])
    if not set(stats["recipients"]) <= set(users):
        raise ValueError("JTL contains a recipient outside the benchmark pool")
    expected = {email: baseline[email] + stats["recipients"].get(email, 0) for email in users}
    print(f"{phase.capitalize()} submissions complete; verifying delivery", flush=True)
    drain_stats = {}
    delivered = wait_delivery(
        case, path, users, verifier, expected, settings["drain_timeout"], drain_stats)
    print(f"{phase.capitalize()} delivery verified", flush=True)
    stats["verified_completion_seconds"] = time.monotonic() - started
    stats["verified_messages_per_second_lower_bound"] = (
        stats["samples_total"] / stats["verified_completion_seconds"]
    )
    stats["baseline"] = baseline
    stats["delivered"] = delivered
    stats.update(drain_stats)
    stats["valid"] = True
    save(directory / ("verified.json" if measured else "result.json"), stats)
    return stats


def host_manifest(execute=command):
    """Describe a host through execute, which runs locally or on the generator."""
    topology = {}
    for line in execute(["sh", "-c", "grep -H . /sys/devices/system/cpu/cpu[0-9]*/topology/thread_siblings_list"]).splitlines():
        path, siblings = line.split(":", 1)
        topology[Path(path).parent.parent.name] = siblings.strip()
    return {
        "utc": datetime.datetime.now(datetime.timezone.utc).isoformat(),
        "uname": execute(["uname", "-a"]), "cpu": execute(["lscpu", "-J"]),
        "cpu_sibling_groups": topology,
        "memory": execute(["cat", "/proc/meminfo"]),
        "mounts": execute(["findmnt", "-J"]),
        "disk": execute(["lsblk", "-J", "-o", "NAME,MODEL,SIZE,ROTA,FSTYPE,MOUNTPOINTS"]),
        "sysctl": execute(["sysctl", "vm.swappiness", "net.core.somaxconn",
                           "net.ipv4.ip_local_port_range"]),
        "packages": execute(["dpkg-query", "-W"]),
    }


def cpu_times(text=None):
    text = Path("/proc/stat").read_text() if text is None else text
    return {
        fields[0]: [int(value) for value in fields[1:9]]
        for line in text.splitlines()
        if (fields := line.split()) and re.fullmatch(r"cpu\d+", fields[0])
    }


def load_cpu_times(settings):
    generator = settings.get("generator")
    return cpu_times(remote_command(generator, ["cat", "/proc/stat"])) if generator else cpu_times()


def cpu_usage(before, after):
    busy, steal = {}, {}
    for cpu, old in before.items():
        delta = [new - previous for previous, new in zip(old, after[cpu])]
        total = sum(delta)
        if total <= 0 or min(delta) < 0:
            raise ValueError(f"Invalid CPU counters for {cpu}")
        busy[cpu] = 100 * (total - delta[3] - delta[4] - delta[7]) / total
        steal[cpu] = 100 * delta[7] / total
    return busy, steal


def selected(values, cpus, role):
    missing = [cpu for cpu in sorted(cpus) if f"cpu{cpu}" not in values]
    if missing:
        raise ValueError(f"{role} CPU set refers to missing CPUs {missing}")
    return [values[f"cpu{cpu}"] for cpu in sorted(cpus)]


def cpu_quality(load, sut, settings):
    """Gate a phase on (before, after) /proc/stat snapshots from the load and SUT hosts."""
    load_busy, load_steal = cpu_usage(*load)
    sut_busy, sut_steal = cpu_usage(*sut)
    load_cpus, sut_cpus = cpu_set(settings["load_cpus"]), cpu_set(settings["sut_cpus"])
    generator_busy = selected(load_busy, load_cpus, "Load")
    steal = selected(load_steal, load_cpus, "Load") + selected(sut_steal, sut_cpus, "SUT")
    return {"load_host_busy_percent": load_busy, "load_host_steal_percent": load_steal,
            "sut_host_busy_percent": sut_busy, "sut_host_steal_percent": sut_steal,
            "separate_generator": bool(settings.get("generator")),
            "load_busy_mean_percent": statistics.fmean(generator_busy),
            "load_busy_max_percent": max(generator_busy),
            "relevant_steal_max_percent": max(steal)}


def resource_counters():
    group = command(["systemctl", "show", "robin-perf.slice", "--property=ControlGroup", "--value"])
    if not group.startswith("/") or ".." in group:
        raise ValueError(f"Invalid benchmark cgroup: {group!r}")
    path = Path("/sys/fs/cgroup") / group.lstrip("/")
    return {
        name: {key: int(value) for key, value in (
            line.split() for line in (path / name).read_text().splitlines()
        )}
        for name in ("memory.events", "cpu.stat")
    }


def summarize(output):
    groups = collections.defaultdict(list)
    for path in sorted(output.glob("*/*/measure/result.json"),
                       key=lambda item: (int(item.relative_to(output).parts[0]), item.parent.parent.name)):
        result = json.loads(path.read_text())
        groups[path.parent.parent.name].append(result)
    summary = {}
    for name, items in groups.items():
        rates = [item["smtp_messages_per_second"] for item in items]
        mean = statistics.fmean(rates)
        summary[name] = {
            "repetitions": len(rates), "smtp_mean": mean,
            "smtp_median": statistics.median(rates), "smtp_min": min(rates), "smtp_max": max(rates),
            "smtp_sample_cv_percent": statistics.stdev(rates) / mean * 100 if len(rates) > 1 else None,
            "per_run_p99_ms": [item["p99_ms"] for item in items],
            "per_run_verified_rate_lower_bound": [
                item["verified_messages_per_second_lower_bound"] for item in items
            ],
            "per_run_mailbox_pending_at_drain_start": [
                item.get("mailbox_pending_at_drain_start") for item in items
            ],
            "per_run_delivery_drain_seconds": [
                item.get("delivery_drain_seconds") for item in items
            ],
        }
    save(output / "summary.json", summary)


def run(settings, state):
    prepared = state / "prepared"
    campaign = json.loads((prepared / "campaign.json").read_text())
    if campaign["settings"] != settings:
        raise ValueError("Settings differ from prepared campaign; use a new perf_state and prepare")
    if campaign["source"] != json.loads((ROOT / "perf-source.json").read_text()):
        raise ValueError("Source release changed; deploy with a new perf_state and prepare")
    if campaign["heap"] != os.environ.get("HEAP") or campaign["jvm_args"] != os.environ.get("JVM_ARGS"):
        raise ValueError("JMeter JVM settings changed since preparation")
    if command(["docker", "ps", "-q"]):
        raise ValueError("Measurement requires an idle dedicated Docker host")
    generator = settings.get("generator")
    if generator:
        check_generator(settings)
        # The stack owns every SUT CPU; the mostly idle runner and verifier share them.
        local_cpus = settings["sut_cpus"]
    else:
        local_cpus = settings["load_cpus"]
        os.sched_setaffinity(0, cpu_set(local_cpus))
    output = state / "results" / datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%S.%fZ")
    output.mkdir(parents=True)
    save(output / "campaign.json", campaign)
    save(output / "host.json", host_manifest())
    if generator:
        save(output / "generator-host.json",
             host_manifest(lambda args: remote_command(generator, args)))
    with (SHARED / "benchmark-users.csv").open(newline="") as stream:
        users = {row["email"]: row["password"] for row in csv.DictReader(stream)}
    with (SHARED / "benchmark-workload.csv").open(newline="") as stream:
        if not {row["RCPT_TO"] for row in csv.DictReader(stream)} <= set(users):
            raise ValueError("Workload includes unknown recipients")
    # PERF_ONLY runs every repetition of one prepared configuration as a separate batch,
    # so a failure stops after one configuration instead of interrupting the whole matrix.
    only = os.environ.get("PERF_ONLY", "").strip()
    if only and only not in settings["configs"]:
        raise ValueError(f"PERF_ONLY={only!r} is not a prepared configuration")
    rng = random.Random(settings["seed"])
    schedule = []
    for repetition in range(1, settings["repetitions"] + 1):
        order = [only] if only else list(settings["configs"])
        rng.shuffle(order)
        schedule.extend((repetition, name) for name in order)
    save(output / "schedule.json", schedule)
    save(output / "selection.json", {"only": only or None})
    os.environ["PERF_LOAD_CPUS"] = local_cpus
    try:
        for repetition, name in schedule:
            case = next(case for case in MATRIX if case["id"] == name)
            directory = output / str(repetition) / name
            directory.mkdir(parents=True)
            config = json.loads((prepared / name / "compose.json").read_text())
            for service_name, service in config["services"].items():
                for index, mount in enumerate(service.get("volumes", [])):
                    if mount["type"] == "bind":
                        origin = Path(mount["source"])
                        target = directory / "binds" / service_name / str(index)
                        target.parent.mkdir(parents=True, exist_ok=True)
                        if origin.is_dir():
                            shutil.copytree(origin, target)
                        else:
                            shutil.copy2(origin, target)
                        mount["source"] = str(target)
            path = directory / "compose.json"
            save(path, config)
            print(f"Repetition {repetition}: {name} -> {directory}", flush=True)
            require_empty_project(config["name"])
            try:
                compose(path, "up", "-d", "--no-build", "--pull", "never")
                deadline = time.monotonic() + 180
                while True:
                    try:
                        with socket.create_connection((smtp_host(settings), 2525), timeout=2) as smtp:
                            smtp.settimeout(2)
                            if not smtp.recv(256).startswith(b"220"):
                                raise ConnectionError("SMTP banner is not 220")
                        baseline = mailbox_counts(case, path, users, campaign["verifier_image"])
                        if baseline != dict.fromkeys(users, 0) or not queue_empty(case, path):
                            raise ValueError("A fresh stack must have empty mailboxes and queues")
                        break
                    except (OSError, imaplib.IMAP4.error, subprocess.CalledProcessError) as error:
                        if time.monotonic() >= deadline:
                            raise
                        print(f"Waiting for {name} readiness: {error}", flush=True)
                        time.sleep(2)
                print(f"{name} readiness verified", flush=True)
                save(directory / "initial-counts.json", baseline)
                ids = compose(path, "ps", "-q").splitlines()
                before = json.loads(command(["docker", "inspect", *ids]))
                save(directory / "containers-before.json", before)
                counters_before = resource_counters()
                save(directory / "resources-before.json", counters_before)
                time.sleep(settings["cooldown"])
                sample(case, path, directory / "warmup", settings["warmup"],
                       settings, users, campaign["verifier_image"], False)
                result = sample(case, path, directory / "measure", settings["duration"],
                                settings, users, campaign["verifier_image"], True)
                after = json.loads(command(["docker", "inspect", *ids]))
                save(directory / "containers-after.json", after)
                counters_after = resource_counters()
                save(directory / "resources-after.json", counters_after)
                if any(counters_after["memory.events"][key] > counters_before["memory.events"][key]
                       for key in ("oom", "oom_kill")):
                    raise RuntimeError("Stack cgroup OOM invalidated the measurement")
                for old, new in zip(before, after):
                    if (new["RestartCount"] != old["RestartCount"] or new["State"]["OOMKilled"]
                            or not new["State"]["Running"]):
                        raise RuntimeError("Container restart/OOM/exit invalidated the measurement")
                save(directory / "measure" / "result.json", result)
            finally:
                try:
                    (directory / "compose.log").write_text(compose(path, "logs", "--no-color"))
                finally:
                    compose(path, "down", "--volumes", "--remove-orphans")
    finally:
        summarize(output)
    save(output / "COMPLETE.json", {"valid": True, "trials": len(schedule)})
    print(output, flush=True)


def pack(destination):
    """Package tracked build inputs, taking .dockerignore from HEAD."""
    tracked = command(["git", "-C", ROOT, "ls-files", "-z", "--cached"]).split("\0")
    build_roots = ("src/", "cfg/", ".perf/")
    build_files = {"pom.xml", "Dockerfile", ".dockerignore"}
    files = {
        path for path in tracked
        if path and (path == ".dockerignore" or (ROOT / path).is_file())
        and (path in build_files or path.startswith(build_roots))
    }
    if command(["git", "-C", ROOT, "ls-tree", "--name-only", "HEAD", "--", ".dockerignore"]):
        files.add(".dockerignore")
    required = {".perf/.shared/benchmark.py", ".perf/.shared/matrix.json"}
    if missing := required - files:
        raise ValueError(f"Benchmark inputs must be tracked or staged before packaging: {sorted(missing)}")
    committed_ignore = None
    if ".dockerignore" in files:
        ignore = ROOT / ".dockerignore"
        if ignore.is_symlink():
            raise ValueError("Source symlinks are not supported: .dockerignore")
        try:
            committed_ignore = subprocess.check_output(
                ["git", "-C", str(ROOT), "show", "HEAD:.dockerignore"],
                stderr=subprocess.PIPE, timeout=300)
        except subprocess.CalledProcessError as error:
            detail = error.stderr.decode(errors="replace").strip()
            raise ValueError(f"Cannot read .dockerignore from HEAD: {detail}") from error
        staged_ignore = command(["git", "-C", ROOT, "diff", "--cached", "--name-only", "--", ".dockerignore"])
        if staged_ignore or not ignore.is_file() or ignore.read_bytes() != committed_ignore:
            print("Warning: local .dockerignore changes are excluded; using the committed version.",
                  file=sys.stderr)
    hashes = {}
    with tarfile.open(destination, "w:gz") as archive:
        for name in sorted(files):
            path = ROOT / name
            if path.is_symlink():
                raise ValueError(f"Source symlinks are not supported: {name}")
            if name == ".dockerignore":
                hashes[name] = hashlib.sha256(committed_ignore).hexdigest()
                entry = tarfile.TarInfo(name)
                entry.mode = 0o644
                entry.size = len(committed_ignore)
                archive.addfile(entry, io.BytesIO(committed_ignore))
            else:
                hashes[name] = hashlib.sha256(path.read_bytes()).hexdigest()
                archive.add(path, arcname=name)
        manifest = json.dumps({
            "head": command(["git", "-C", ROOT, "rev-parse", "HEAD"]),
            "working_tree": command(["git", "-C", ROOT, "status", "--short", "--untracked-files=no"]),
            "sha256": hashes,
        }, indent=2).encode()
        entry = tarfile.TarInfo("perf-source.json")
        entry.size = len(manifest)
        archive.addfile(entry, io.BytesIO(manifest))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("pack", "prepare", "run", "list"))
    parser.add_argument("--settings", type=Path)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    if args.action == "list":
        print("\n".join(case["id"] for case in MATRIX))
        return
    if args.action == "pack":
        pack(args.output)
        return
    settings = json.loads(args.settings.read_text())
    validate(settings)
    state = Path(settings["state"])
    state.mkdir(parents=True, exist_ok=True)
    # Share one lock across all campaigns on the host.
    with (state.parent / "benchmark.lock").open("w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if args.action == "prepare":
            prepare(settings, state)
        else:
            run(settings, state)


if __name__ == "__main__":
    main()
