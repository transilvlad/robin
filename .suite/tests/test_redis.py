import os
import subprocess
import time
import unittest

from docker_fixture import DockerFixture, SUITE, run
from test_compose import production_model
from test_rspamd import production_redis


@unittest.skipUnless(os.environ.get("ROBIN_SUITE_DOCKER_TEST") == "1",
                     "Opt in to isolated Docker acceptance")
class RedisDurabilityDockerTest(unittest.TestCase):
    def command(self, fixture, *arguments, **kwargs):
        password = (fixture.root / ".suite" / "secrets" / "redis_password").read_text().strip()
        return run(*fixture.command, "exec", "-T", "redis", "env", f"REDISCLI_AUTH={password}",
                   "redis-cli", "--raw", *arguments, **kwargs).strip()

    def info(self, fixture, section):
        return dict(line.split(":", 1) for line in self.command(fixture, "info", section).splitlines()
                    if ":" in line and not line.startswith("#"))

    def wait_for_aof(self, fixture):
        for _ in range(100):
            state = self.info(fixture, "persistence")
            if (state["aof_enabled"] == "1" and state["aof_rewrite_in_progress"] == "0"
                    and state.get("aof_rewrite_scheduled", "0") == "0"
                    and state["aof_last_bgrewrite_status"] == "ok"
                    and int(state["aof_current_size"]) > 0):
                return
            time.sleep(0.1)
        self.fail("AOF conversion did not complete successfully")

    def test_memory_pressure_preserves_keys_and_aof_survives_abrupt_restart(self):
        with DockerFixture() as fixture:
            production_redis(fixture, production_model(fixture))
            fixture.start()
            self.assertEqual("maxmemory-policy\nnoeviction", self.command(fixture, "config", "get", "maxmemory-policy"))
            self.assertEqual("appendfsync\neverysec", self.command(fixture, "config", "get", "appendfsync"))
            self.assertEqual("OK", self.command(fixture, "set", "fixture:preserved", "yes"))
            used = int(self.info(fixture, "memory")["used_memory"])
            self.assertEqual("OK", self.command(fixture, "config", "set", "maxmemory", str(used + 512 * 1024)))
            for attempt in range(100):
                result = self.command(fixture, "-x", "set", f"fixture:pressure:{attempt}", input="x" * 65536)
                if result.startswith("OOM"):
                    break
                self.assertEqual("OK", result)
            else:
                self.fail("Memory pressure did not produce an explicit write refusal")
            self.assertEqual("yes", self.command(fixture, "get", "fixture:preserved"))
            self.assertEqual("0", self.info(fixture, "stats")["evicted_keys"])
            self.assertEqual("OK", self.command(fixture, "config", "set", "maxmemory", "192mb"))
            self.assertEqual("OK", self.command(fixture, "config", "set", "appendfsync", "always"))
            self.assertEqual("OK", self.command(fixture, "set", "fixture:durable", "after-pressure"))
            self.assertEqual("OK", self.command(fixture, "config", "rewrite"))
            run(*fixture.command, "kill", "-s", "SIGKILL", "redis")
            fixture.start()
            self.assertEqual("yes", self.command(fixture, "get", "fixture:preserved"))
            self.assertEqual("after-pressure", self.command(fixture, "get", "fixture:durable"))
            self.assertEqual("appendfsync\neverysec", self.command(fixture, "config", "get", "appendfsync"))
            self.assertEqual("maxmemory\n201326592", self.command(fixture, "config", "get", "maxmemory"))

    def test_a_first_start_that_failed_does_not_block_the_next(self):
        with DockerFixture() as fixture:
            service = production_redis(fixture, production_model(fixture))
            secret = next(mount for mount in service["volumes"] if ":/run/secrets/redis_auth.acl" in mount)
            broken = fixture.root / "broken.acl"
            broken.write_text("user default not-a-rule\n")
            service["volumes"][service["volumes"].index(secret)] = f"{broken}:/run/secrets/redis_auth.acl:ro"
            with self.assertRaises(RuntimeError) as failed:
                fixture.start()
            self.assertNotIn("requires verified AOF conversion", str(failed.exception))
            service["volumes"][service["volumes"].index(f"{broken}:/run/secrets/redis_auth.acl:ro")] = secret
            fixture.start()
            self.assertEqual("OK", self.command(fixture, "set", "fixture:first", "yes"))

    def test_rdb_only_upgrade_refuses_until_explicit_online_aof_conversion(self):
        with DockerFixture() as fixture:
            service = production_redis(fixture, production_model(fixture))
            production = service["command"]
            legacy = ["sh", "-ec",
                      "if [ ! -f /data/redis.conf ]; then "
                      "printf 'dir /data\\nsave 60 1\\nprotected-mode yes\\n' > /data/redis.conf; fi; "
                      "exec redis-server /data/redis.conf --include /run/secrets/redis_auth.conf"]
            service["command"] = legacy
            fixture.start()
            self.assertEqual("OK", self.command(fixture, "set", "fixture:legacy", "preserved"))
            self.assertEqual("OK", self.command(fixture, "save"))
            before = run(*fixture.command, "exec", "-T", "redis", "sha256sum", "/data/dump.rdb")
            run(*fixture.command, "kill", "-s", "SIGKILL", "redis")
            service["command"] = production
            with self.assertRaisesRegex(RuntimeError, "requires verified AOF conversion"):
                fixture.start()
            service["command"] = legacy
            fixture.start()
            self.assertEqual(before, run(*fixture.command, "exec", "-T", "redis", "sha256sum", "/data/dump.rdb"))
            self.assertEqual("preserved", self.command(fixture, "get", "fixture:legacy"))
            self.assertEqual("OK", self.command(fixture, "config", "set", "appendonly", "yes"))
            self.wait_for_aof(fixture)
            self.assertEqual("OK", self.command(fixture, "config", "rewrite"))
            run(*fixture.command, "stop", "redis")
            service["command"] = production
            fixture.start()
            self.assertEqual("preserved", self.command(fixture, "get", "fixture:legacy"))


@unittest.skipUnless(os.environ.get("ROBIN_SUITE_DOCKER_TEST") == "1",
                     "Opt in to isolated Docker acceptance")
class RedisPrivilegeDockerTest(unittest.TestCase):
    """The production command bypasses the image entrypoint's own privilege drop."""

    def test_upgraded_root_owned_data_is_served_by_the_redis_user(self):
        self.assert_served_by_the_redis_user()

    def test_a_setpriv_that_cannot_set_the_user_is_passed_over(self):
        # BusyBox has a setpriv without --reuid; older Redis images ship it next to gosu.
        self.assert_served_by_the_redis_user({
            "setpriv": "#!/bin/sh\necho 'setpriv: unrecognized option: reuid' >&2\nexit 1\n",
            "gosu": "#!/bin/sh\nshift\nexec /bin/setpriv --reuid redis --regid redis --clear-groups \"$@\"\n"})

    def assert_served_by_the_redis_user(self, tools=None):
        with DockerFixture() as fixture:
            source = production_model(fixture)["services"]["suite-redis"]
            image = source["image"]
            volume, name = fixture.project + "-data", fixture.project + "-redis"
            secrets = fixture.root / ".suite" / "secrets"
            mounts = ["--mount", f"type=volume,src={volume},dst=/data"]
            for path, target in ((SUITE / "etc" / "redis" / "start.sh", "/etc/redis/suite-start.sh"),
                                 (SUITE / "etc" / "redis" / "production.conf", "/etc/redis/suite-production.conf"),
                                 *((secrets / file, "/run/secrets/" + file) for file in
                                   ("redis_auth.conf", "redis_auth.acl", "redis_password"))):
                mounts += ["--mount", f"type=bind,src={path},dst={target},readonly"]
            limits = ["--network", "none", "--memory", "128m", "--cpus", "0.5", "--pids-limit", "64",
                      "--security-opt", "no-new-privileges:true"]
            if tools:
                # Found before the image's own tools.
                directory = fixture.root / "tools"
                directory.mkdir()
                for tool, script in tools.items():
                    (directory / tool).write_bytes(script.encode())
                    (directory / tool).chmod(0o755)
                path = run("docker", "run", "--rm", "--entrypoint", "sh", image, "-c", "echo $PATH").strip()
                mounts += ["--mount", f"type=bind,src={directory},dst=/fixture-tools,readonly",
                           "--env", "PATH=/fixture-tools:" + path]
            password = (secrets / "redis_password").read_text().strip()
            try:
                # A dataset written by the former root process, as on an existing install.
                run("docker", "run", "--rm", *limits, "--mount", f"type=volume,src={volume},dst=/data",
                    "--entrypoint", "sh", image, "-ec",
                    "redis-server --dir /data --appendonly yes --daemonize yes; sleep 1; "
                    "redis-cli set fixture:legacy preserved; redis-cli shutdown; "
                    "printf 'loglevel warning\\nprotected-mode yes\\n' > /data/redis.conf; "
                    "test \"$(stat -c %u /data/appendonlydir)\" = 0")
                run("docker", "run", "-d", "--name", name, *limits, *mounts, image, *source["command"])
                for _ in range(100):
                    reply = subprocess.run(["docker", "exec", "-e", f"REDISCLI_AUTH={password}", name,
                                            "redis-cli", "--raw", "get", "fixture:legacy"],
                                           capture_output=True, text=True)
                    if reply.stdout.strip() == "preserved":
                        break
                    time.sleep(0.2)
                else:
                    self.fail("Redis did not serve the upgraded dataset:\n"
                              + run("docker", "logs", "--tail", "40", name))
                redis = run("docker", "exec", name, "id", "-u", "redis").strip()
                status = run("docker", "exec", name, "cat", "/proc/1/status")
                self.assertIn(f"Uid:\t{redis}\t{redis}\t{redis}\t{redis}", status)
                self.assertEqual(redis, run("docker", "exec", name, "stat", "-c", "%u",
                                            "/data/appendonlydir").strip())
                self.assertEqual("OK", run("docker", "exec", "-e", f"REDISCLI_AUTH={password}", name,
                                           "redis-cli", "--raw", "config", "rewrite").strip())
            finally:
                subprocess.run(["docker", "rm", "-f", name], capture_output=True)
                subprocess.run(["docker", "volume", "rm", volume], capture_output=True)
