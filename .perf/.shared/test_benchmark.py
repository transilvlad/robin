import collections
import csv
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import socketserver
import subprocess
import tempfile
import threading
import time
import tarfile
import unittest
from unittest.mock import patch

SPEC = importlib.util.spec_from_file_location("benchmark", Path(__file__).with_name("benchmark.py"))
benchmark = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(benchmark)


class BenchmarkTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def jtl(self, rows):
        path = self.root / "samples.jtl"
        with path.open("w", newline="") as stream:
            writer = csv.DictWriter(stream, fieldnames=("timeStamp", "elapsed", "success", "RCPT_TO"))
            writer.writeheader()
            writer.writerows(rows)
        return path

    def test_analysis_excludes_ramp_and_boundary_crossing_samples_but_verifies_all(self):
        rows = [
            {"timeStamp": 1000 + second * 1000, "elapsed": 100, "success": "true", "RCPT_TO": "a@b"}
            for second in range(10)
        ]
        rows.append({"timeStamp": 10950, "elapsed": 100, "success": "true", "RCPT_TO": "c@b"})
        result = benchmark.analyze(self.jtl(rows), 2, 10, .8)
        self.assertEqual(11, result["samples_total"])
        self.assertEqual(8, result["samples_measured"])
        self.assertEqual(1, result["smtp_messages_per_second"])
        self.assertEqual({"a@b": 10, "c@b": 1}, result["recipients"])
        self.assertEqual(100, result["p99_ms"])

    def test_smtp_failure_invalidates_run_even_outside_measurement_window(self):
        rows = [
            {"timeStamp": 1000, "elapsed": 100, "success": "false", "RCPT_TO": "a@b"},
            {"timeStamp": 9000, "elapsed": 100, "success": "true", "RCPT_TO": "a@b"},
        ]
        with self.assertRaisesRegex(ValueError, "SMTP failures"):
            benchmark.analyze(self.jtl(rows), 2, 10, .8)

    def test_empty_and_truncated_measurements_fail(self):
        with self.assertRaisesRegex(ValueError, "no samples"):
            benchmark.analyze(self.jtl([]), 0, 10, .9)
        rows = [{"timeStamp": 1000, "elapsed": 100, "success": "true", "RCPT_TO": "a@b"}]
        with self.assertRaisesRegex(ValueError, "too short"):
            benchmark.analyze(self.jtl(rows), 0, 30, .9)

    def test_isolation_uses_total_stack_budget_and_named_postfix_spool(self):
        config = {
            "name": "user-project",
            "volumes": {"data": {"name": "user-data"}},
            "networks": {"default": {"name": "user-network"}},
            "services": {
                "postfix": {"ports": [{"target": 25, "published": "2525"}]},
                "robin": {"healthcheck": {"test": ["CMD", "java"]}},
                "postgres": {"healthcheck": {"test": ["CMD", "pg_isready"]}},
            }
        }
        actual = benchmark.isolated_config(config, {"id": "test"}, {"sut_cpus": "2-7"})
        self.assertNotIn("name", actual["volumes"]["data"])
        self.assertNotIn("name", actual["networks"]["default"])
        self.assertEqual("127.0.0.1", actual["services"]["postfix"]["ports"][0]["host_ip"])
        self.assertEqual("/var/spool/postfix", actual["services"]["postfix"]["volumes"][0]["target"])
        self.assertEqual({"disable": True}, actual["services"]["robin"]["healthcheck"])
        self.assertIn("test", actual["services"]["postgres"]["healthcheck"])
        for service in actual["services"].values():
            self.assertEqual("2-7", service["cpuset"])
            self.assertEqual("robin-perf.slice", service["cgroup_parent"])

    def test_existing_project_resources_prevent_a_run(self):
        for kind, responses in (
                ("containers", ["existing"]),
                ("volumes", ["", "existing"]),
                ("networks", ["", "", "existing"])):
            with self.subTest(kind=kind), patch.object(benchmark, "command", side_effect=responses) as run:
                with self.assertRaisesRegex(ValueError, f"existing {kind}"):
                    benchmark.require_empty_project("rperf-test")
                for call in run.call_args_list:
                    self.assertIn("label=com.docker.compose.project=rperf-test", call.args[0])

    def test_queue_contract_uses_file_override_and_rejects_mislabeled_inline(self):
        (self.root / "queue.json5").write_text("{\n enabled: true,\n}")
        override = self.root / "inline.json5"
        override.write_text("{\n enabled: false,\n}")
        config = {"services": {"robin": {"volumes": [
            {"type": "bind", "source": str(self.root), "target": "/usr/local/robin/cfg"},
            {"type": "bind", "source": str(override), "target": "/usr/local/robin/cfg/queue.json5"},
        ]}}}
        case = {"id": "robin-test", "path": "inline"}
        benchmark.check_queue_contract(config, case)
        override.write_text("{\n enabled: true,\n}")
        with self.assertRaisesRegex(ValueError, "queue enablement"):
            benchmark.check_queue_contract(config, case)

    def test_duplicates_cannot_cancel_out_a_missing_recipient(self):
        expected = {"a@b": 1, "c@b": 1}
        with patch.object(benchmark, "mailbox_counts", return_value={"a@b": 2, "c@b": 0}):
            with self.assertRaisesRegex(ValueError, "unexpected deliveries"):
                benchmark.wait_delivery({}, None, expected, None, expected, 1)

    def test_probe_failure_is_not_an_empty_mailbox(self):
        with patch.object(benchmark, "mailbox_counts", side_effect=OSError("probe failed")):
            with self.assertRaisesRegex(OSError, "probe failed"):
                benchmark.wait_delivery({}, None, {"a@b": 0}, None, {"a@b": 0}, 1)

    def test_missing_delivery_or_pending_queue_fails(self):
        for actual, empty in (({"a@b": 0}, True), ({"a@b": 1}, False)):
            with self.subTest(actual=actual, empty=empty):
                with patch.object(benchmark, "mailbox_counts", return_value=actual), \
                        patch.object(benchmark, "queue_empty", return_value=empty):
                    with self.assertRaises(TimeoutError):
                        benchmark.wait_delivery({}, None, {"a@b": 0}, None, {"a@b": 1}, -1)

    def test_delivery_progress_is_throttled_and_still_requires_empty_queue(self):
        counts = [{"a@b": 0}, {"a@b": 0}, {"a@b": 1}, {"a@b": 1}]
        drain_stats = {}
        with patch.object(benchmark, "mailbox_counts", side_effect=counts), \
                patch.object(benchmark, "queue_empty", side_effect=[False, True]) as empty, \
                patch.object(benchmark.time, "monotonic", side_effect=[0, 0, 2, 31, 33]), \
                patch.object(benchmark.time, "sleep"), \
                patch("builtins.print") as output:
            self.assertEqual({"a@b": 1}, benchmark.wait_delivery(
                {}, None, {"a@b": 0}, None, {"a@b": 1}, 60, drain_stats))
        self.assertEqual(2, empty.call_count)
        self.assertEqual(3, output.call_count)
        self.assertIn("0/1", output.call_args_list[0].args[0])
        self.assertIn("1/1", output.call_args_list[1].args[0])
        self.assertEqual(1, drain_stats["mailbox_pending_at_drain_start"])
        self.assertEqual(33, drain_stats["delivery_drain_seconds"])

    def test_disjoint_cpu_sets_are_required(self):
        available = sorted(os.sched_getaffinity(0))
        with self.assertRaisesRegex(ValueError, "disjoint"):
            benchmark.validate({"sut_cpus": str(available[0]), "load_cpus": str(available[0])})

    GENERATOR = {"address": "10.110.0.3", "user": "root", "smtp_host": "10.110.0.2",
                 "home": "/opt/robin-perf", "key": "/etc/robin-perf/generator_ed25519",
                 "known_hosts": "/etc/robin-perf/known_hosts"}

    def test_generator_must_use_distinct_private_addresses_and_fixed_paths(self):
        benchmark.validate_generator(dict(self.GENERATOR))
        for change in ({"smtp_host": "10.110.0.3"}, {"address": "1.1.1.1"},
                       {"smtp_host": "127.0.0.1"}, {"home": "/tmp"}, {"key": "relative"},
                       {"extra": "x"}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                benchmark.validate_generator({**self.GENERATOR, **change})

    def test_two_host_mode_publishes_only_smtp_on_the_private_address(self):
        config = {"services": {"robin": {"ports": [
            {"target": 25, "published": "2525"}, {"target": 8080, "published": "28080"}
        ]}}}
        actual = benchmark.isolated_config(
            config, {"id": "test"}, {"sut_cpus": "0-1", "generator": self.GENERATOR})
        ports = actual["services"]["robin"]["ports"]
        self.assertEqual(["10.110.0.2", "127.0.0.1"], [port["host_ip"] for port in ports])

    def test_remote_jmeter_targets_private_smtp_and_fetches_results(self):
        settings = {"generator": self.GENERATOR, "load_cpus": "0-1", "threads": 20, "ramp": 5,
                    "drain_timeout": 60}
        work = benchmark.GENERATOR_STATE + "/trial.Ab12Cd34"
        remote = []

        def fake_run(args, stdout=None, **kwargs):
            remote.append(args[-1])
            if args[-1].startswith("cat "):
                stdout.write(args[-1])

        with patch.object(benchmark, "remote_command", side_effect=[work, ""]) as command, \
                patch.object(benchmark.subprocess, "run", side_effect=fake_run), \
                patch.dict(os.environ, {"HEAP": "-Xms2g -Xmx2g"}, clear=True):
            benchmark.run_jmeter(settings, self.root, 300)
        jmeter = remote[0]
        self.assertTrue(jmeter.startswith("timeout 360 env 'HEAP=-Xms2g -Xmx2g' taskset -c 0-1 jmeter"))
        self.assertIn("-JsmtpHost=10.110.0.2", jmeter)
        self.assertIn(f"-l {work}/samples.jtl", jmeter)
        self.assertIn("/opt/robin-perf/current/.perf/.shared/performance-test.jmx", jmeter)
        self.assertEqual(f"cat {work}/samples.jtl", (self.root / "samples.jtl").read_text())
        self.assertEqual(["rm", "-rf", "--", work], command.call_args_list[-1].args[1])

    def test_unexpected_remote_work_directory_is_never_removed(self):
        settings = {"generator": self.GENERATOR, "drain_timeout": 60}
        with patch.object(benchmark, "remote_command", return_value="/") as command:
            with self.assertRaisesRegex(ValueError, "Unexpected generator work directory"):
                benchmark.run_jmeter(settings, self.root, 300)
        self.assertEqual(1, command.call_count)

    def test_cpu_quality_uses_counter_deltas_not_guest_time_twice(self):
        old = {"cpu0": [0] * 8, "cpu1": [0] * 8}
        new = {"cpu0": [40, 0, 10, 50, 0, 0, 0, 0],
               "cpu1": [60, 0, 10, 28, 0, 0, 0, 2]}
        result = benchmark.cpu_quality((old, new), (old, new), {"load_cpus": "0", "sut_cpus": "1"})
        self.assertEqual(50, result["load_busy_mean_percent"])
        self.assertEqual(50, result["load_busy_max_percent"])
        self.assertEqual(2, result["relevant_steal_max_percent"])

    def test_cpu_quality_rejects_a_saturated_generator_core_hidden_by_mean(self):
        old = {"cpu0": [0] * 8, "cpu1": [0] * 8}
        new = {"cpu0": [100, 0, 0, 0, 0, 0, 0, 0],
               "cpu1": [0, 0, 0, 100, 0, 0, 0, 0]}
        result = benchmark.cpu_quality((old, new), (old, new), {"load_cpus": "0-1", "sut_cpus": "1"})
        self.assertEqual(50, result["load_busy_mean_percent"])
        self.assertEqual(100, result["load_busy_max_percent"])

    def test_cpu_quality_gates_each_host_on_its_own_counters(self):
        idle = {"cpu0": [0] * 8, "cpu1": [0] * 8}
        generator = {"cpu0": [90, 0, 0, 10, 0, 0, 0, 0], "cpu1": [10, 0, 0, 90, 0, 0, 0, 0]}
        sut = {"cpu0": [50, 0, 0, 40, 0, 0, 0, 10], "cpu1": [50, 0, 0, 50, 0, 0, 0, 0]}
        result = benchmark.cpu_quality((idle, generator), (idle, sut), {"load_cpus": "0-1", "sut_cpus": "0-1"})
        self.assertEqual(90, result["load_busy_max_percent"])
        self.assertEqual(10, result["relevant_steal_max_percent"])
        with self.assertRaisesRegex(ValueError, "missing CPUs"):
            benchmark.cpu_quality((idle, generator), (idle, sut), {"load_cpus": "0-3", "sut_cpus": "0"})

    def test_cpu_times_parses_remote_proc_stat_text(self):
        text = "cpu  9 9 9 9 9 9 9 9 0 0\ncpu0 1 2 3 4 5 6 7 8 0 0\nintr 1\n"
        self.assertEqual({"cpu0": [1, 2, 3, 4, 5, 6, 7, 8]}, benchmark.cpu_times(text))

    def test_cpu_sibling_groups_must_not_cross_generator_and_server_sets(self):
        def siblings(path):
            return {"cpu0": "0-1", "cpu1": "0-1", "cpu2": "2-3", "cpu3": "2-3"}[
                path.parts[-3]
            ]

        with patch.object(Path, "read_text", autospec=True, side_effect=siblings):
            with self.assertRaisesRegex(ValueError, "split across or outside"):
                benchmark.validate_cpu_topology({0, 2}, {1, 3})

    def test_cpu_sibling_groups_cannot_include_unallocated_cpus(self):
        with patch.object(Path, "read_text", autospec=True, return_value="0-1"):
            with self.assertRaisesRegex(ValueError, "split across or outside"):
                benchmark.validate_cpu_topology({0}, {2})

    def test_only_completed_measurements_enter_summary(self):
        good = self.root / "1" / "good" / "measure"
        good.mkdir(parents=True)
        benchmark.save(good / "result.json", {
            "smtp_messages_per_second": 10, "p99_ms": 20,
            "verified_messages_per_second_lower_bound": 8,
            "mailbox_pending_at_drain_start": 3, "delivery_drain_seconds": 12
        })
        (self.root / "1" / "failed" / "measure").mkdir(parents=True)
        benchmark.summarize(self.root)
        summary = json.loads((self.root / "summary.json").read_text())
        self.assertEqual(["good"], list(summary))
        self.assertEqual([3], summary["good"]["per_run_mailbox_pending_at_drain_start"])
        self.assertEqual([12], summary["good"]["per_run_delivery_drain_seconds"])

    def test_run_is_complete_only_after_container_state_checks(self):
        state = self.root / "state"
        prepared = state / "prepared"
        (prepared / "stalwart-bare").mkdir(parents=True)
        shared = self.root / "shared"
        shared.mkdir()
        (shared / "benchmark-users.csv").write_text("email,password\na@b,fixture\n")
        (shared / "benchmark-workload.csv").write_text("MAIL_FROM,RCPT_TO\na@b,a@b\n")
        source = {"head": "fixture"}
        benchmark.save(self.root / "perf-source.json", source)
        settings = {"configs": ["stalwart-bare"], "repetitions": 1, "seed": 1,
                    "load_cpus": "0", "cooldown": 0, "warmup": 2, "duration": 3}
        benchmark.save(prepared / "campaign.json", {
            "source": source, "settings": settings, "verifier_image": "fixture",
            "heap": os.environ.get("HEAP"), "jvm_args": os.environ.get("JVM_ARGS")
        })
        benchmark.save(prepared / "stalwart-bare" / "compose.json",
                       {"name": "rperf-stalwart-bare", "services": {}})
        result = {"smtp_messages_per_second": 10, "p99_ms": 20,
                  "verified_messages_per_second_lower_bound": 8}

        def fake_sample(case, path, directory, *args):
            directory.mkdir()
            return result

        for restart, oom in ((False, False), (True, False), (False, True)):
            with self.subTest(restart=restart, oom=oom):
                states = [
                    [{"RestartCount": 0, "State": {"Running": True, "OOMKilled": False}}],
                    [{"RestartCount": int(restart), "State": {"Running": True, "OOMKilled": False}}],
                ]

                def fake_command(args, **kwargs):
                    return json.dumps(states.pop(0)) if args[:2] == ["docker", "inspect"] else ""

                with patch.multiple(benchmark, ROOT=self.root, SHARED=shared), \
                        patch.object(benchmark, "host_manifest", return_value={}), \
                        patch.object(benchmark, "command", side_effect=fake_command), \
                        patch.object(benchmark, "compose", return_value="container-id"), \
                        patch.object(benchmark, "mailbox_counts", return_value={"a@b": 0}), \
                        patch.object(benchmark, "queue_empty", return_value=True), \
                        patch.object(benchmark, "resource_counters", side_effect=[
                            {"memory.events": {"oom": 0, "oom_kill": 0}},
                            {"memory.events": {"oom": int(oom), "oom_kill": int(oom)}}
                        ]), \
                        patch.object(benchmark, "sample", side_effect=fake_sample), \
                        patch.object(benchmark.time, "sleep"), \
                        patch.object(benchmark.os, "sched_setaffinity"), \
                        patch.object(benchmark.socket, "create_connection") as smtp, \
                        patch.dict(os.environ):
                    smtp.return_value.__enter__.return_value.recv.return_value = b"220 fixture"
                    if restart or oom:
                        with self.assertRaisesRegex(RuntimeError, "restart/OOM|cgroup OOM"):
                            benchmark.run(settings, state)
                    else:
                        benchmark.run(settings, state)
        campaigns = list((state / "results").iterdir())
        self.assertEqual(1, sum((path / "COMPLETE.json").exists() for path in campaigns))
        self.assertEqual(1, sum((path / "1/stalwart-bare/measure/result.json").exists() for path in campaigns))


class SourceArchiveTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        subprocess.run(["git", "init", "-q", str(self.root)], check=True)
        for name, contents in {
            ".dockerignore": "committed-rule\n",
            ".perf/.shared/benchmark.py": "runner",
            ".perf/.shared/matrix.json": "[]",
        }.items():
            file = self.root / name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text(contents)
        subprocess.run(["git", "-C", str(self.root), "add", "--",
                        ".dockerignore", ".perf/.shared/benchmark.py",
                        ".perf/.shared/matrix.json"], check=True)
        subprocess.run(["git", "-C", str(self.root), "-c", "user.name=Test",
                        "-c", "user.email=test@example.test", "-c", "commit.gpgsign=false",
                        "commit", "-qm", "fixture"], check=True)

    def test_snapshot_contains_only_tracked_build_inputs(self):
        tracked = {
            "src/main/java/Example.java": "tracked",
            "doc/user/server.md": "documentation",
        }
        for name, contents in tracked.items():
            file = self.root / name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text(contents)
        subprocess.run(["git", "-C", str(self.root), "add", "--", *tracked], check=True)
        (self.root / "src/main/java/untracked.txt").write_text("untracked")
        (self.root / "src/main/java/ignored-example.txt").write_text("ignored")
        (self.root / ".git/info/exclude").write_text("src/main/java/ignored-example.txt\n")
        path = self.root / "source.tar.gz"
        ignore = self.root / ".dockerignore"
        for local_contents in ("committed-rule\n", "committed-rule\nlocal-only-rule\n", None):
            with self.subTest(local_contents=local_contents):
                if local_contents is None:
                    ignore.unlink()
                else:
                    ignore.write_text(local_contents)
                    if local_contents != "committed-rule\n":
                        subprocess.run(["git", "-C", str(self.root), "add", "--", ".dockerignore"], check=True)
                with patch.object(benchmark, "ROOT", self.root), \
                        patch("sys.stderr", new_callable=io.StringIO) as warning:
                    benchmark.pack(path)
                if local_contents == "committed-rule\n":
                    self.assertEqual("", warning.getvalue())
                else:
                    self.assertIn("using the committed version", warning.getvalue())
                with tarfile.open(path) as archive:
                    names = archive.getnames()
                    self.assertNotIn("src/main/java/ignored-example.txt", names)
                    self.assertNotIn("src/main/java/untracked.txt", names)
                    self.assertFalse(any("/results/" in name or name.startswith(".git/") for name in names))
                    self.assertEqual(b"committed-rule\n", archive.extractfile(".dockerignore").read())
                    manifest = json.load(archive.extractfile("perf-source.json"))
                    self.assertEqual(hashlib.sha256(b"committed-rule\n").hexdigest(),
                                     manifest["sha256"][".dockerignore"])
                    self.assertIn(".perf/.shared/benchmark.py", manifest["sha256"])
                    self.assertIn("src/main/java/Example.java", names)
                    self.assertNotIn("doc/user/server.md", names)
                    self.assertNotIn("untracked.txt", manifest["working_tree"])

    def test_staged_ignore_change_warns_when_worktree_matches_head(self):
        ignore = self.root / ".dockerignore"
        ignore.write_text("staged-only-rule\n")
        subprocess.run(["git", "-C", str(self.root), "add", "--", ".dockerignore"], check=True)
        ignore.write_text("committed-rule\n")
        path = self.root / "source.tar.gz"
        with patch.object(benchmark, "ROOT", self.root), \
                patch("sys.stderr", new_callable=io.StringIO) as warning:
            benchmark.pack(path)
        self.assertIn("using the committed version", warning.getvalue())
        with tarfile.open(path) as archive:
            self.assertEqual(b"committed-rule\n", archive.extractfile(".dockerignore").read())

    def test_staged_ignore_deletion_still_uses_committed_file(self):
        subprocess.run(["git", "-C", str(self.root), "rm", "-q", "--", ".dockerignore"], check=True)
        path = self.root / "source.tar.gz"
        with patch.object(benchmark, "ROOT", self.root), \
                patch("sys.stderr", new_callable=io.StringIO) as warning:
            benchmark.pack(path)
        self.assertIn("using the committed version", warning.getvalue())
        with tarfile.open(path) as archive:
            self.assertEqual(b"committed-rule\n", archive.extractfile(".dockerignore").read())
            manifest = json.load(archive.extractfile("perf-source.json"))
            self.assertEqual(hashlib.sha256(b"committed-rule\n").hexdigest(),
                             manifest["sha256"][".dockerignore"])

    def test_snapshot_rejects_ignore_file_not_present_in_head(self):
        subprocess.run(["git", "-C", str(self.root), "rm", "-q", "--", ".dockerignore"], check=True)
        subprocess.run(["git", "-C", str(self.root), "-c", "user.name=Test",
                        "-c", "user.email=test@example.test", "-c", "commit.gpgsign=false",
                        "commit", "-qm", "remove fixture"], check=True)
        (self.root / ".dockerignore").write_text("staged-only-rule\n")
        subprocess.run(["git", "-C", str(self.root), "add", "--", ".dockerignore"], check=True)
        path = self.root / "source.tar.gz"
        with patch.object(benchmark, "ROOT", self.root):
            with self.assertRaisesRegex(ValueError, "Cannot read .dockerignore from HEAD"):
                benchmark.pack(path)
        self.assertFalse(path.exists())


class SmtpHandler(socketserver.StreamRequestHandler):
    def handle(self):
        self.wfile.write(b"220 benchmark ESMTP\r\n")
        recipient = None
        while line := self.rfile.readline():
            verb = line.split(b" ", 1)[0].strip().upper()
            if verb == b"QUIT":
                self.wfile.write(b"221 bye\r\n")
                return
            if verb == b"RCPT":
                recipient = line.decode().split("<")[1].split(">")[0]
            if verb == b"DATA":
                self.wfile.write(b"354 end with dot\r\n")
                while (body := self.rfile.readline()) != b".\r\n":
                    if not body:
                        return
                self.server.recipients[recipient] += 1
                time.sleep(.01)
            self.wfile.write(b"250 OK\r\n")


class SmtpServer(socketserver.ThreadingTCPServer):
    daemon_threads = True
    allow_reuse_address = True


@unittest.skipUnless(shutil.which("docker"), "Docker Compose CLI not installed")
class ComposeContractTest(unittest.TestCase):
    def test_every_configuration_resolves_with_isolation_and_correct_queue_path(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "compose.json"
            for case in benchmark.MATRIX:
                with self.subTest(case=case["id"]):
                    source = benchmark.ROOT / ".perf" / case["directory"] / case["compose"]
                    config = json.loads(benchmark.command([
                        "docker", "compose", "-f", source, "config", "--format", "json"
                    ]))
                    self.assertIn(case["service"], config["services"])
                    benchmark.check_queue_contract(config, case)
                    benchmark.save(path, benchmark.isolated_config(config, case, {"sut_cpus": "2-7"}))
                    benchmark.compose(path, "config", "--quiet")


@unittest.skipUnless(shutil.which("jmeter"), "JMeter CLI not installed")
class JMeterContractTest(unittest.TestCase):
    def test_real_plan_obeys_duration_and_records_recipient_without_listener_output(self):
        with tempfile.TemporaryDirectory() as temp, SmtpServer(("127.0.0.1", 0), SmtpHandler) as server:
            server.recipients = collections.Counter()
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                root = Path(temp)
                subprocess.run([
                    "jmeter", "-n", "-t", str(benchmark.SHARED / "performance-test.jmx"),
                    "-l", str(root / "samples.jtl"), "-j", str(root / "jmeter.log"),
                    "-Jthreads=1", "-Jloops=-1", "-Jscheduled=true", "-JdurationSeconds=4",
                    "-JrampSeconds=0", f"-JsmtpPort={server.server_address[1]}",
                    f"-JworkloadCsv={benchmark.SHARED / 'benchmark-workload.csv'}",
                    "-Jsample_variables=RCPT_TO"
                ], cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=True, timeout=30)
                result = benchmark.analyze(root / "samples.jtl", 0, 4, .7)
                self.assertGreater(result["samples_total"], 1)
                self.assertEqual(dict(server.recipients), result["recipients"])
                self.assertFalse((root / "results").exists())
            finally:
                server.shutdown()
                thread.join()


if __name__ == "__main__":
    unittest.main()
