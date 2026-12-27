import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import unittest
import uuid

from docker_fixture import SUITE, run


GARAGE_IMAGE = os.environ.get("ROBIN_TEST_GARAGE_IMAGE", "dxflrs/garage:v2.1.0")
NGINX_IMAGE = os.environ.get("ROBIN_TEST_NGINX_IMAGE", "nginx:alpine")
HELPER_IMAGE = os.environ.get("ROBIN_TEST_HELPER_IMAGE", "alpine:3.23")
POSTGRES_BASE_IMAGE = os.environ.get("ROBIN_TEST_POSTGRES_BACKREST_BASE", "postgres:18")
S3_HOST = "s3.drill.test"
S3_KEY = "GK" + "0123456789abcdef01234567"
S3_SECRET = "0123456789abcdef" * 4
GARAGE_CONFIG = """metadata_dir = "/var/lib/garage/meta"
data_dir = "/var/lib/garage/data"
db_engine = "sqlite"
replication_factor = 1
rpc_bind_addr = "[::]:3901"
rpc_public_addr = "127.0.0.1:3901"
rpc_secret = "{secret}"
[s3_api]
s3_region = "garage"
api_bind_addr = "[::]:3900"
"""
# TLS in front of Garage, as pgBackRest reaches S3 only over HTTPS.
NGINX_CONFIG = """events {}
http {
  server {
    listen 443 ssl;
    server_name %s;
    ssl_certificate /etc/nginx/s3.crt;
    ssl_certificate_key /etc/nginx/s3.key;
    client_max_body_size 0;
    proxy_request_buffering off;
    location / {
      proxy_pass http://garage:3900;
      proxy_set_header Host $host;
      proxy_http_version 1.1;
    }
  }
}
""" % S3_HOST
HEALTHCHECK = "pg_isready -h 127.0.0.1 -U postgres -d robin"
SCRIPTS = (
    ("postgres-entrypoint.sh", "suite-start.sh"), ("etc/postgres/lib.sh", "suite-lib.sh"),
    ("etc/postgres/hba.sh", "suite-hba.sh"), ("etc/postgres/replication-role.sh", "suite-replication-role.sh"),
    ("etc/postgres/pgbackrest-archive-push.sh", "suite-pgbackrest-archive-push.sh"),
    ("etc/postgres/pgbackrest-archive-s3.sh", "suite-pgbackrest-archive-s3.sh"),
    ("etc/postgres/standby.sh", "suite-standby.sh"),
)


class Drill:
    """Throwaway rpgdrill-* containers, volumes, network and image; never the suite's own."""

    def __init__(self):
        self.prefix = "rpgdrill-" + uuid.uuid4().hex[:8]
        self.temporary = tempfile.TemporaryDirectory(prefix="rpgdrill-")
        self.root = Path(self.temporary.name)
        self.network = self.prefix + "-net"
        self.image = self.prefix + "-postgres"
        self.containers, self.volumes, self.images, self.networks = [], [], [], []
        self.timings = {}

    def name(self, role):
        return f"{self.prefix}-{role}"

    def volume(self, role):
        name = self.name(role)
        if name not in self.volumes:
            run("docker", "volume", "create", name)
            self.volumes.append(name)
        return name

    def remove_volume(self, role):
        name = self.name(role)
        run("docker", "volume", "rm", name)
        self.volumes.remove(name)

    def file(self, name, content, mode=0o600):
        path = self.root / name
        path.write_text(content, encoding="utf-8")
        path.chmod(mode)
        return path

    def docker_run(self, role, *arguments):
        name = self.name(role)
        if name not in self.containers:
            self.containers.append(name)
        return run("docker", "run", "-d", "--name", name, "--network", self.network, *arguments).strip()

    def remove(self, role):
        name = self.name(role)
        run("docker", "rm", "-f", "-v", name)
        self.containers.remove(name)

    def logs(self, role):
        return subprocess.run(["docker", "logs", self.name(role)], stdout=subprocess.PIPE,
                              stderr=subprocess.STDOUT, text=True, timeout=60).stdout

    def dump(self):
        """Prints the end of each PostgreSQL log, past pgBackRest's hints, and its processes,
        to see why a step failed."""
        for name in self.containers:
            if name.endswith(("-garage", "-s3")):
                continue
            result = subprocess.run(["docker", "logs", name], stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT, text=True, timeout=60)
            lines = [line for line in result.stdout.splitlines()
                     if line.strip() and not line.startswith(" ") and "DETAIL:" not in line]
            processes = subprocess.run(
                ["docker", "exec", name, "sh", "-c", "for p in /proc/[0-9]*; do echo \"${p#/proc/} "
                 "$(tr '\\0' ' ' < $p/cmdline 2>/dev/null)\"; done"],
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=60).stdout
            print(f"\n--- {name}\n" + "\n".join(lines[-80:]) + f"\n--- {name} processes\n{processes}")

    def close(self):
        for name in self.containers:
            subprocess.run(["docker", "rm", "-f", "-v", name], capture_output=True, timeout=120)
        for name in self.volumes:
            subprocess.run(["docker", "volume", "rm", name], capture_output=True, timeout=60)
        for name in self.networks:
            subprocess.run(["docker", "network", "rm", name], capture_output=True, timeout=60)
        for name in self.images:
            subprocess.run(["docker", "image", "rm", name], capture_output=True, timeout=60)
        self.temporary.cleanup()


def wait_until(check, timeout, message, interval=1):
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        try:
            last = check()
            if last:
                return last
        except subprocess.CalledProcessError as error:
            last = error.stderr
        time.sleep(interval)
    raise AssertionError(f"{message} (last: {last})")


@unittest.skipUnless(os.environ.get("ROBIN_SUITE_DOCKER_TEST") == "1",
                     "Opt in to the isolated PostgreSQL standby and backup drill")
class PostgresReplicaDrillTest(unittest.TestCase):
    """The suite's PostgreSQL image and scripts with real pgBackRest, a streaming
    standby and self-hosted S3 (Garage behind TLS signed by a private CA)."""

    def setUp(self):
        self.drill = Drill()
        self.addCleanup(self.drill.close)
        self.addCleanup(self.report)

    def report(self):
        if self.drill.timings:
            print("\nPostgreSQL drill timings (seconds):",
                  ", ".join(f"{name} {value:.1f}" for name, value in self.drill.timings.items()))

    def timed(self, name, started):
        self.drill.timings[name] = time.monotonic() - started

    # The pieces Compose would start from the replica and S3 overlays.

    def start_s3(self):
        drill = self.drill
        run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-subj", "/CN=rpgdrill CA",
            "-keyout", str(drill.root / "ca.key"), "-out", str(drill.root / "ca.crt"))
        run("openssl", "req", "-new", "-newkey", "rsa:2048", "-nodes", "-subj", f"/CN={S3_HOST}",
            "-keyout", str(drill.root / "s3.key"), "-out", str(drill.root / "s3.csr"))
        drill.file("s3.ext", f"subjectAltName=DNS:{S3_HOST}\n")
        run("openssl", "x509", "-req", "-in", str(drill.root / "s3.csr"), "-CA", str(drill.root / "ca.crt"),
            "-CAkey", str(drill.root / "ca.key"), "-set_serial", "1", "-days", "1",
            "-extfile", str(drill.root / "s3.ext"), "-out", str(drill.root / "s3.crt"))
        garage = drill.file("garage.toml", GARAGE_CONFIG.format(secret=uuid.uuid4().hex + uuid.uuid4().hex))
        drill.docker_run("garage", "--network-alias", "garage", "--tmpfs", "/var/lib/garage",
                         "-v", f"{garage}:/etc/garage.toml:ro", GARAGE_IMAGE)

        def garage_cli(*arguments):
            return run("docker", "exec", drill.name("garage"), "/garage", *arguments)

        node = wait_until(lambda: garage_cli("node", "id", "-q").strip()[:16], 60, "Garage did not start")
        garage_cli("layout", "assign", "-z", "drill", "-c", "4G", node)
        garage_cli("layout", "apply", "--version", "1")
        garage_cli("bucket", "create", "robin-backups")
        garage_cli("key", "import", "--yes", "-n", "drill", S3_KEY, S3_SECRET)
        garage_cli("bucket", "allow", "--read", "--write", "--owner", "robin-backups", "--key", "drill")
        nginx = drill.file("nginx.conf", NGINX_CONFIG, 0o644)
        drill.docker_run("s3", "--network-alias", S3_HOST, "-v", f"{nginx}:/etc/nginx/nginx.conf:ro",
                         "-v", f"{drill.root / 's3.crt'}:/etc/nginx/s3.crt:ro",
                         "-v", f"{drill.root / 's3.key'}:/etc/nginx/s3.key:ro", NGINX_IMAGE)

    def postgres(self, role, data, script, repository="repository", s3_path="/robin", s3_ca="ca.crt", environment=(),
                 command=()):
        """A PostgreSQL server as the replica and S3 overlays define it, on volume data."""
        drill = self.drill
        arguments = ["--init", "--memory", "1g", "--memory-swap", "1g", "--cpus", "2", "--pids-limit", "256",
                     "--shm-size", "128m", "--security-opt", "no-new-privileges:true",
                     "--tmpfs", "/var/log", "--tmpfs", "/etc/pgbackrest/conf.d:rw,noexec,nosuid,nodev,size=1m,mode=0700",
                     "-v", f"{drill.volume(data)}:/var/lib/postgresql",
                     "-v", f"{drill.volume(repository)}:/var/lib/pgbackrest" + (":ro" if script == "standby" else ""),
                     "-v", f"{drill.root / 'replication_password'}:/run/secrets/postgres_replication_password:ro",
                     "-v", f"{drill.root / 'backup_s3'}:/run/secrets/postgres_backup_s3:ro",
                     "-v", f"{drill.root / s3_ca}:/run/secrets/postgres_backup_s3_ca:ro",
                     "-e", "POSTGRES_PASSWORD=drill-only", "-e", "POSTGRES_DB=robin",
                     "-e", "POSTGRES_S3_QUEUE_MAX=4GB", "-e", "PGBACKREST_REPO2_TYPE=s3",
                     "-e", f"PGBACKREST_REPO2_PATH={s3_path}", "-e", "PGBACKREST_REPO2_S3_BUCKET=robin-backups",
                     "-e", f"PGBACKREST_REPO2_S3_ENDPOINT={S3_HOST}", "-e", "PGBACKREST_REPO2_S3_REGION=garage",
                     "-e", "PGBACKREST_REPO2_S3_URI_STYLE=path", "-e", "PGBACKREST_REPO2_STORAGE_PORT=443",
                     "-e", "PGBACKREST_REPO2_RETENTION_FULL=2", "-e", "PGBACKREST_REPO2_CIPHER_TYPE=aes-256-cbc"]
        for source, target in SCRIPTS:
            arguments += ["-v", f"{SUITE / source}:/etc/postgresql/{target}:ro"]
        if script == "standby":
            arguments += ["--network-alias", "postgres-standby", "-e", "PGBACKREST_REPO=1", "--entrypoint", "sh"]
            command = ["/etc/postgresql/suite-standby.sh"]
        else:
            arguments += ["-e", "POSTGRES_WAL_ARCHIVE=true", "-e", "PGBACKREST_ARCHIVE_PUSH_QUEUE_MAX=4GB",
                          # Small enough for the drill to outrun it.
                          "-e", "POSTGRES_MAX_SLOT_WAL_KEEP_SIZE=48MB", "--entrypoint", "sh"]
            command = ["/etc/postgresql/suite-start.sh",
                       *(command or ["postgres", "-c", "max_wal_size=64MB", "-c", "min_wal_size=32MB"])]
        for variable in environment:
            arguments += ["-e", variable]
        if script == "restore":
            drill.containers.append(drill.name(role))
            return run("docker", "run", "--rm", "--name", drill.name(role), "--network", drill.network,
                       *arguments, drill.image, *command, timeout=600)
        if script == "primary":
            arguments += ["--network-alias", "postgres-backend"]
        drill.docker_run(role, *arguments, drill.image, *command)
        # The suite's healthcheck.
        wait_until(lambda: self.exec(role, "sh", "-c", HEALTHCHECK), 120,
                   f"{role} did not take connections:\n{drill.logs(role)}")

    def exec(self, role, *command, user="postgres", **kwargs):
        return run("docker", "exec", "-u", user, self.drill.name(role), *command, **kwargs)

    def sql(self, role, statement):
        return self.exec(role, "psql", "-X", "-q", "-At", "-v", "ON_ERROR_STOP=1", "-d", "robin", "-c", statement).strip()

    def pgbackrest(self, role, *arguments):
        return self.exec(role, "pgbackrest", *arguments, timeout=600)

    def switch_wal(self, role, rows=20000):
        """Writes about rows kilobytes of WAL and archives the segment holding it."""
        return self.sql(role, "CREATE TABLE IF NOT EXISTS filler (value text);"
                              f"INSERT INTO filler SELECT repeat('x', 1000) FROM generate_series(1, {rows});"
                              "SELECT pg_walfile_name(pg_switch_wal());")

    def info(self, role):
        return json.loads(self.pgbackrest(role, "info", "--output=json"))[0]

    def archived(self, role, segment, repositories=(1, 2)):
        archives = self.info(role)["archive"]
        return all(any((archive.get("max") or "") >= segment for archive in archives
                       if archive["database"]["repo-key"] == repository) for repository in repositories)

    def queue(self, role):
        return self.exec(role, "ls", "/var/lib/postgresql/pgbackrest-s3-queue", user="root").split()

    def streaming(self, primary):
        return self.sql(primary, "SELECT state FROM pg_stat_replication WHERE application_name = 'suite_standby'") \
            == "streaming"

    def caught_up(self, primary, standby):
        lsn = self.sql(primary, "SELECT pg_current_wal_lsn()")
        return self.sql(standby, f"SELECT pg_last_wal_replay_lsn() >= '{lsn}'") == "t"

    def writable(self, role):
        return self.sql(role, "SELECT NOT pg_is_in_recovery()") == "t"

    def test_archive_standby_slot_s3_failover_and_restores(self):
        try:
            self.drill_steps()
        except BaseException as error:
            self.drill.dump()
            if isinstance(error, subprocess.CalledProcessError):
                print(f"\n--- {error.cmd[:6]}\n{error.stdout}\n{error.stderr}")
            raise

    def drill_steps(self):
        drill = self.drill
        drill.file("replication_password", uuid.uuid4().hex)
        drill.file("backup_s3", f"[global]\nrepo2-s3-key={S3_KEY}\nrepo2-s3-key-secret={S3_SECRET}\n"
                                f"repo2-cipher-pass={uuid.uuid4().hex}\n")
        run("docker", "network", "create", drill.network)
        drill.networks.append(drill.network)
        started = time.monotonic()
        run("docker", "build", "-q", "-t", drill.image, "--build-arg", f"POSTGRES_IMAGE={POSTGRES_BASE_IMAGE}",
            str(SUITE / "etc" / "postgres"), timeout=900)
        drill.images.append(drill.image)
        self.timed("image build", started)
        self.start_s3()

        # WAL archiving to the local repository and, through the queue, to S3
        # with only the private CA's secret to trust it.
        self.postgres("primary", "data-a", "primary")
        # The healthcheck passed only after the image's first start had initialised
        # the database with a server on its socket alone.
        self.assertIn("PostgreSQL init process complete", drill.logs("primary"))
        wait_until(lambda: "Created replication slot suite_standby" in drill.logs("primary"), 180,
                   "the primary did not create the standby's slot")
        self.pgbackrest("primary", "stanza-create")
        self.pgbackrest("primary", "check")
        # An empty CA secret, as init-secrets.sh creates, trusts the image's public
        # CAs instead, so the private CA's endpoint is refused.
        self.exec("primary", "test", "-s", "/etc/ssl/certs/ca-certificates.crt")
        drill.file("empty-ca", "", 0o644)
        with self.assertRaises(subprocess.CalledProcessError) as refused:
            self.postgres("public-ca", "data-public-ca", "restore", s3_ca="empty-ca",
                          command=("pgbackrest", "--repo=2", "repo-ls"))
        self.assertIn("certificate", (refused.exception.stdout + refused.exception.stderr).lower())
        self.pgbackrest("primary", "backup", "--type=full")
        self.pgbackrest("primary", "backup", "--repo=2", "--type=full")
        segment = self.switch_wal("primary")
        wait_until(lambda: self.archived("primary", segment), 60, "WAL did not reach both repositories")
        wait_until(lambda: not self.queue("primary"), 60, "the S3 queue did not empty")
        # Segments before stanza-create fail; none since.
        archiver = self.sql("primary", "SELECT archived_count > 0, coalesce(last_failed_time < last_archived_time, true)"
                                       " FROM pg_stat_archiver")
        self.assertEqual("t|t", archiver)
        self.assertEqual({1, 2}, {backup["database"]["repo-key"] for backup in self.info("primary")["backup"]})

        # A standby fills itself from the primary and streams.
        started = time.monotonic()
        self.postgres("standby", "data-b", "standby")
        wait_until(lambda: self.streaming("primary"), 180, "the standby did not stream")
        self.timed("standby fill to streaming", started)
        self.sql("primary", "CREATE TABLE drill (step text); INSERT INTO drill VALUES ('streamed')")
        wait_until(lambda: self.sql("standby", "SELECT count(*) FROM drill") == "1", 30, "nothing was replayed")

        # A standby away for longer than max_slot_wal_keep_size loses its slot;
        # the primary creates it again and the standby streams once it caught up.
        run("docker", "stop", drill.name("standby"))
        wait_until(lambda: (self.switch_wal("primary", 10000), self.sql("primary", "CHECKPOINT"),
                            self.sql("primary", "SELECT wal_status FROM pg_replication_slots"))[2] == "lost",
                   120, "the slot was not invalidated", interval=0)
        started = time.monotonic()
        wait_until(lambda: self.sql("primary", "SELECT wal_status IS NULL AND invalidation_reason IS NULL "
                                               "FROM pg_replication_slots WHERE slot_name = 'suite_standby'") == "t",
                   90, "the invalidated slot was not created again")
        self.timed("invalidated slot recreated", started)
        self.assertIn("Replication slot suite_standby was invalidated", drill.logs("primary"))
        started = time.monotonic()
        run("docker", "start", drill.name("standby"))
        wait_until(lambda: self.streaming("primary"), 180, "the standby did not stream again")
        self.timed("standby back to streaming", started)
        self.assertIn(self.sql("primary", "SELECT wal_status FROM pg_replication_slots"), ("reserved", "extended"))

        # An S3 outage holds back only the S3 copy; its push survives being killed.
        run("docker", "stop", drill.name("s3"))
        failed = self.sql("primary", "SELECT failed_count FROM pg_stat_archiver")
        segments = [self.switch_wal("primary", 1000) for _ in range(3)]
        wait_until(lambda: self.archived("primary", segments[-1], (1,)), 60, "the local archive fell behind")
        self.assertEqual(failed, self.sql("primary", "SELECT failed_count FROM pg_stat_archiver"))
        self.assertTrue(set(segments).issubset(self.queue("primary")))
        wait_until(lambda: "Cannot push" in drill.logs("primary"), 30, "the S3 outage was not reported")
        self.exec("primary", "sh", "-c", "for process in /proc/[0-9]*; do "
                                         "case \"$(tr '\\0' ' ' < $process/cmdline 2>/dev/null)\" in "
                                         "'sh /etc/postgresql/suite-pgbackrest-archive-s3.sh'*) kill -9 ${process#/proc/} ;; "
                                         "esac; done", user="root")
        wait_until(lambda: "pgbackrest-archive-s3.sh stopped with status" in drill.logs("primary"), 30,
                   "the S3 push's end was not reported")
        started = time.monotonic()
        run("docker", "start", drill.name("s3"))
        wait_until(lambda: not self.queue("primary"), 120, "the S3 queue did not drain")
        self.timed("S3 queue drained after the outage", started)
        self.assertTrue(self.archived("primary", segments[-1]))

        # Failover: the primary is killed, the standby promoted, and PostgreSQL
        # started on its volume as the documentation's volume swap does.
        self.sql("primary", "INSERT INTO drill VALUES ('before failover')")
        wait_until(lambda: self.caught_up("primary", "standby"), 30, "the standby fell behind")
        started = time.monotonic()
        run("docker", "kill", drill.name("primary"))
        self.assertEqual("t", self.sql("standby", "SELECT pg_promote()"))
        self.timed("failover: kill to promoted", started)
        run("docker", "stop", drill.name("standby"))
        drill.remove("primary")
        drill.remove("standby")
        # A swap that names an empty volume creates no database beside a
        # repository that has one: the local repository, or on another host,
        # whose local one is empty, the S3 repository.
        for repository in ("repository", "repository-other-host"):
            with self.assertRaises(subprocess.CalledProcessError) as refused:
                self.postgres("empty-" + repository, "data-empty", "restore", repository=repository,
                              command=("postgres",))
            self.assertIn("Not creating a database", refused.exception.stdout + refused.exception.stderr)
        self.postgres("primary", "data-b", "primary")
        wait_until(lambda: self.writable("primary"), 60, "the promoted data did not take writes")
        self.timed("failover: kill to writes on the swapped volume", started)
        self.assertEqual("2", self.sql("primary", "SELECT count(*) FROM drill"))
        self.pgbackrest("primary", "check")
        self.pgbackrest("primary", "backup", "--type=full")
        self.pgbackrest("primary", "backup", "--repo=2", "--type=full")
        # The former primary's volume is emptied and the standby filled again.
        drill.remove_volume("data-a")
        started = time.monotonic()
        self.postgres("standby", "data-a", "standby")
        wait_until(lambda: self.streaming("primary"), 180, "the rebuilt standby did not stream")
        self.timed("standby rebuilt after failover", started)

        # Point-in-time restore of a dropped table, through the entrypoint as
        # "docker compose run --rm --no-deps suite-postgres pgbackrest restore" runs it.
        self.sql("primary", "CREATE TABLE pitr (value integer); INSERT INTO pitr VALUES (42)")
        time.sleep(1)
        target = self.sql("primary", "SELECT now()")
        time.sleep(1)
        segment = self.sql("primary", "DROP TABLE pitr; SELECT pg_walfile_name(pg_switch_wal())")
        wait_until(lambda: self.archived("primary", segment, (1,)), 60, "the drop was not archived")
        run("docker", "stop", drill.name("standby"), drill.name("primary"))
        self.postgres("restore", "data-b", "restore", command=(
            "pgbackrest", "restore", "--delta", "--type=time", f"--target={target}", "--target-action=promote"))
        started = time.monotonic()
        run("docker", "start", drill.name("primary"))
        wait_until(lambda: self.writable("primary"), 120, "the restored primary did not leave recovery")
        self.timed("point-in-time restore: start to writes", started)
        self.assertEqual("42", self.sql("primary", "SELECT value FROM pitr"))
        self.pgbackrest("primary", "backup", "--type=full")
        segment = self.switch_wal("primary", 1000)
        wait_until(lambda: self.archived("primary", segment), 60, "the restored timeline was not archived")
        drill.remove("standby")
        drill.remove_volume("data-a")
        self.postgres("standby", "data-a", "standby")
        wait_until(lambda: self.streaming("primary"), 180, "the standby did not stream after the restore")
        # The restore left its target in postgresql.auto.conf, which the standby's copy of the data holds too.
        self.sql("primary", "INSERT INTO pitr VALUES (43)")
        wait_until(lambda: self.sql("standby", "SELECT count(*) FROM pitr") == "2", 60,
                   "the standby did not replay past the restore's target")

        # A cold copy of the data started against the same repository continues
        # a timeline whose later WAL the repository already holds.
        run("docker", "stop", drill.name("standby"), drill.name("primary"))
        drill.volume("data-cold")
        run("docker", "run", "--rm", "--network", "none", "-v", f"{drill.name('data-b')}:/from:ro",
            "-v", f"{drill.name('data-cold')}:/to", HELPER_IMAGE, "cp", "-a", "/from/.", "/to/")
        run("docker", "start", drill.name("primary"))
        wait_until(lambda: self.writable("primary"), 60, "the primary did not start again")
        segments = [self.switch_wal("primary", 1000) for _ in range(3)]
        wait_until(lambda: self.archived("primary", segments[-1]), 60, "WAL after the copy was not archived")
        run("docker", "stop", drill.name("primary"))
        self.postgres("cold", "data-cold", "primary")
        for _ in range(3):
            self.switch_wal("cold", 1000)
        wait_until(lambda: self.sql("cold", "SELECT failed_count > 0 FROM pg_stat_archiver") == "t", 60,
                   "the cold copy archived into WAL the repository already had")
        self.assertIn("already exists", drill.logs("cold"))
        # Documented: start it on a new, empty repository (and S3 path) instead.
        drill.remove("cold")
        self.postgres("cold", "data-cold", "primary", repository="repository-cold", s3_path="/robin-cold")
        self.pgbackrest("cold", "stanza-create")
        self.pgbackrest("cold", "check")
        self.pgbackrest("cold", "backup", "--type=full")
        segment = self.switch_wal("cold", 1000)
        wait_until(lambda: self.archived("cold", segment), 60, "the new repository did not archive")
        self.assertEqual("t", self.sql(
            "cold", "SELECT last_archived_wal >= '%s' FROM pg_stat_archiver" % segment))


if __name__ == "__main__":
    unittest.main()
