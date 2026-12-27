import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import unittest

from docker_fixture import DockerFixture, SUITE, run


def suite_lib(root, *replacements):
    """Writes the shared PostgreSQL helpers under root, with test paths."""
    source = (SUITE / "etc" / "postgres" / "lib.sh").read_text()
    for original, replacement in replacements:
        source = source.replace(original, str(replacement))
    path = root / "suite-lib.sh"
    path.write_text(source)
    return path


# Runs install without -o/-g, which need root.
INSTALL_WITHOUT_OWNER = """#!/usr/bin/env python3
import os, sys
args = sys.argv[1:]
for option in ('-o', '-g'):
    index = args.index(option)
    del args[index:index + 2]
os.execv('/usr/bin/install', ['install', *args])
"""


@unittest.skipUnless(os.name == "posix", "Requires a POSIX shell")
class PostgresEntrypointTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix="robin-postgres-entrypoint-")
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.secrets = self.root / "secrets"
        self.secrets.mkdir()
        self.logs = self.root / "logs"
        self.logs.mkdir()
        self.tls = self.root / "tls"
        self.repository = self.root / "pgbackrest"
        self.repository.mkdir()
        self.data = self.root / "data"
        self.data.mkdir()
        self.arguments = self.root / "arguments"
        self.installs = self.root / "installs"
        tools = self.root / "bin"
        tools.mkdir()
        (tools / "chown").write_text("#!/bin/sh\nexit 0\n")
        (tools / "install").write_text("""#!/usr/bin/env python3
import json, os, sys
args = sys.argv[1:]
with open(os.environ['INSTALL_CALLS'], 'a') as calls:
    calls.write(json.dumps(args) + '\\n')
for option in ('-o', '-g'):
    index = args.index(option)
    del args[index:index + 2]
os.execv('/usr/bin/install', ['install', *args])
""")
        entrypoint = tools / "entrypoint"
        entrypoint.write_text('#!/bin/sh\nprintf "%s\\n" "$@" > "$ARGUMENTS"\n')
        self.setups = self.root / "setups"
        # The shared helpers, with pgBackRest's setup recorded; a server starts either way.
        lib = self.root / "lib.sh"
        shared = suite_lib(self.root, ("/var/lib/pgbackrest", self.repository),
                           ("/etc/postgresql/suite-lib.sh", self.root / "suite-lib.sh"))
        lib.write_text(f". {shared}\n"
                       'pgbackrest_setup() {\n    echo "setup${1:+ $1}" >> "$SETUP_CALLS"\n'
                       '    [ "${1:-}" = --server ] || return "${SETUP_STATUS:-0}"\n}\n')
        # "gosu postgres test ..." checks access as this user.
        (tools / "gosu").write_text('#!/bin/sh\ncase "$2" in test|sh) shift; exec "$@" ;; esac\n'
                                    'printf "%s\\n" "$@" > "$ARGUMENTS"\n')
        (tools / "id").write_text("#!/bin/sh\necho 999\n")
        self.hba = self.root / "hba"
        hba = tools / "hba"
        hba.write_text('#!/bin/sh\nprintf "%s\\n" "$@" > "$HBA_CALLS"\n')
        self.role = self.root / "role"
        role = tools / "replication-role"
        role.write_text('#!/bin/sh\necho started > "$ROLE_CALLS"\n')
        self.queue = self.root / "s3-queue"
        self.shipper = self.root / "shipper"
        (tools / "archive-s3").write_text('#!/bin/sh\necho started > "$SHIPPER_CALLS"\n')
        for path in tools.iterdir():
            path.chmod(0o700)
        source = (SUITE / "postgres-entrypoint.sh").read_text()
        for original, replacement in (
            ("/var/log", self.logs), ("/run/secrets", self.secrets),
            ("/etc/postgresql/tls", self.tls), ("/var/lib/pgbackrest", self.repository),
            ("/usr/local/bin/docker-entrypoint.sh", entrypoint),
            ("/etc/postgresql/suite-lib.sh", lib),
            ("/etc/postgresql/suite-hba.sh", hba), ("/etc/postgresql/suite-replication-role.sh", role),
            ("/var/lib/postgresql/pgbackrest-s3-queue", self.queue),
            ("/var/lib/postgresql/pgbackrest-archive-gap", self.root / "archive-gap"),
            ("/etc/postgresql/suite-pgbackrest-archive-s3.sh", tools / "archive-s3"),
        ):
            source = source.replace(original, str(replacement))
        self.script = self.root / "start.sh"
        self.script.write_text(source)
        self.environment = {**os.environ, "PATH": str(tools) + ":" + os.environ["PATH"],
                            "ARGUMENTS": str(self.arguments), "INSTALL_CALLS": str(self.installs),
                            "SETUP_CALLS": str(self.setups), "HBA_CALLS": str(self.hba),
                            "ROLE_CALLS": str(self.role), "SHIPPER_CALLS": str(self.shipper),
                            "PGDATA": str(self.data)}
        for name in ("POSTGRES_TLS_REQUIRED", "POSTGRES_WAL_ARCHIVE", "POSTGRES_ARCHIVE_TIMEOUT",
                     "POSTGRES_MAX_SLOT_WAL_KEEP_SIZE", "PGBACKREST_REPO2_TYPE", "POSTGRES_S3_QUEUE_MAX"):
            self.environment.pop(name, None)

    def start(self):
        return subprocess.run(["sh", str(self.script), "postgres", "-c", "shared_buffers=32MB"],
                              env=self.environment, text=True, capture_output=True, timeout=10)

    def test_without_tls_preserves_arguments_and_does_not_copy_secrets(self):
        result = self.start()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["postgres", "-c", "shared_buffers=32MB"],
                         self.arguments.read_text().splitlines())
        self.assertFalse(self.installs.exists())
        self.assertFalse(self.hba.exists())
        self.assertFalse(self.role.exists())

    def test_wal_archiving_refuses_an_image_without_pgbackrest(self):
        self.environment["POSTGRES_WAL_ARCHIVE"] = "true"
        self.environment["PATH"] = str(self.root / "bin") + ":/usr/bin:/bin"
        result = self.start()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("needs the suite PostgreSQL image with pgBackRest", result.stderr)
        self.assertFalse(self.arguments.exists())

    def test_wal_archiving_archives_through_pgbackrest_and_allows_replication(self):
        (self.root / "bin" / "pgbackrest").write_text("#!/bin/sh\nexit 0\n")
        (self.root / "bin" / "pgbackrest").chmod(0o700)
        self.environment["POSTGRES_WAL_ARCHIVE"] = "true"
        self.assertEqual(0, self.start().returncode)
        self.assertEqual(["setup --server"], self.setups.read_text().splitlines())
        self.assertEqual(["postgres", "-c", "shared_buffers=32MB",
                          "-c", "hba_file=/etc/postgresql/suite-hba.conf",
                          "-c", "archive_mode=on",
                          "-c", "archive_command=sh /etc/postgresql/suite-pgbackrest-archive-push.sh %p",
                          "-c", "archive_timeout=60",
                          "-c", "max_slot_wal_keep_size=8GB"],
                         self.arguments.read_text().splitlines())

        # Without TLS, other hosts cannot replicate; the primary keeps the
        # replicator role. Without S3, nothing is queued for it.
        self.assertEqual(["/etc/postgresql/suite-hba.conf", "false"], self.hba.read_text().splitlines())
        self.wait_for(self.role)
        self.assertFalse(self.queue.exists())
        self.assertFalse(self.shipper.exists())

        self.environment["POSTGRES_ARCHIVE_TIMEOUT"] = "30"
        self.environment["POSTGRES_MAX_SLOT_WAL_KEEP_SIZE"] = "20GB"
        self.assertEqual(0, self.start().returncode)
        arguments = self.arguments.read_text().splitlines()
        self.assertIn("archive_timeout=30", arguments)
        self.assertIn("max_slot_wal_keep_size=20GB", arguments)

    def wait_for(self, path):
        deadline = time.monotonic() + 10
        while not path.exists():
            self.assertLess(time.monotonic(), deadline, f"{path} was not written")
            time.sleep(0.05)

    def enable_wal_archiving(self):
        (self.root / "bin" / "pgbackrest").write_text("#!/bin/sh\nexit 0\n")
        (self.root / "bin" / "pgbackrest").chmod(0o700)
        self.environment["POSTGRES_WAL_ARCHIVE"] = "true"

    def test_s3_copy_is_queued_and_pushed_in_the_background(self):
        self.enable_wal_archiving()
        self.environment["PGBACKREST_REPO2_TYPE"] = "s3"
        result = self.start()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue(self.queue.is_dir())
        self.wait_for(self.shipper)
        self.assertNotIn("POSTGRES_S3_QUEUE_MAX", result.stderr)

    def test_an_unreadable_s3_queue_limit_is_reported_once_at_start(self):
        self.enable_wal_archiving()
        self.environment["PGBACKREST_REPO2_TYPE"] = "s3"
        for limit, valid in (("8gb", True), ("1.5GB", False), ("xGB", False), ("08GB", False), ("4G", False)):
            with self.subTest(limit=limit):
                self.environment["POSTGRES_S3_QUEUE_MAX"] = limit
                result = self.start()
                self.assertEqual(0, result.returncode, result.stderr)
                warning = f"POSTGRES_S3_QUEUE_MAX must be a size such as 4GB, not {limit}; the S3 queue holds up to 4GB"
                self.assertEqual(0 if valid else 1, result.stderr.count(warning), result.stderr)

    def test_wal_archiving_with_tls_requires_tls_from_other_hosts(self):
        self.enable_wal_archiving()
        for name in ("postgres_tls_cert", "postgres_tls_key"):
            (self.secrets / name).write_text(name)
        result = self.start()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["/etc/postgresql/suite-hba.conf", "true"], self.hba.read_text().splitlines())

    def test_a_gap_in_the_archive_is_reported_at_every_start(self):
        self.enable_wal_archiving()
        self.assertNotIn("archive has a gap", self.start().stderr)
        (self.root / "archive-gap").write_text("2026-10-20T00:00:00Z 000000010000000000000003 was left out\n")
        for _ in range(2):
            result = self.start()
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("archive has a gap: 2026-10-20T00:00:00Z 000000010000000000000003", result.stderr)
        # A full data volume leaves the file empty.
        (self.root / "archive-gap").write_text("")
        self.assertIn("archive has a gap: the data volume was too full", self.start().stderr)

    def test_backup_storage_does_not_decide_whether_postgresql_starts(self):
        self.enable_wal_archiving()
        # A network share that squashes root refuses chown.
        (self.root / "bin" / "chown").write_text(
            f"#!/bin/sh\ncase \"$*\" in *{self.repository}*) echo 'Operation not permitted' >&2; exit 1 ;; esac\n")
        result = self.start()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("postgres can write there, so archiving works", result.stderr)
        self.assertIn("archive_mode=on", self.arguments.read_text().splitlines())

        if os.geteuid() != 0:
            self.repository.chmod(0o500)
            self.addCleanup(self.repository.chmod, 0o700)
            self.arguments.unlink()
            result = self.start()
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("postgres (uid 999) cannot write to", result.stderr)
            self.assertTrue(self.arguments.exists())

        # Nor does the S3 repository's configuration: the server's setup never fails.
        self.assertEqual(["setup --server"], self.setups.read_text().splitlines()[-1:])

    def test_an_empty_volume_gets_no_database_beside_a_repository_in_use(self):
        self.enable_wal_archiving()
        # As after a failover whose volume swap names the empty volume.
        stanza = self.repository / "backup" / "robin"
        stanza.mkdir(parents=True)
        (stanza / "backup.info").write_text("")
        result = self.start()
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn("Not creating a database", result.stderr)
        self.assertFalse(self.arguments.exists())

        # On another host the local repository is empty, and the S3 one has the database.
        shutil.rmtree(self.repository / "backup")
        self.environment["PGBACKREST_REPO2_TYPE"] = "s3"
        (self.root / "bin" / "pgbackrest").write_text(
            '#!/bin/sh\ncase "$*" in *info*) echo \'[{"db":[{"id":1}],"name":"robin"}]\' ;; esac\n')
        result = self.start()
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn("Not creating a database", result.stderr)
        self.assertFalse(self.arguments.exists())

        # A volume that holds a database starts beside either.
        (self.data / "PG_VERSION").write_text("18\n")
        result = self.start()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue(self.arguments.exists())

    def test_pgbackrest_commands_run_as_postgres_without_server_arguments(self):
        (self.root / "bin" / "pgbackrest").write_text("#!/bin/sh\nexit 0\n")
        (self.root / "bin" / "pgbackrest").chmod(0o700)
        # As in a restore with the archiving and TLS overlays applied.
        self.environment["POSTGRES_WAL_ARCHIVE"] = "true"
        self.environment["POSTGRES_TLS_REQUIRED"] = "true"
        result = subprocess.run(["sh", str(self.script), "pgbackrest", "restore", "--repo=2"],
                                env=self.environment, text=True, capture_output=True, timeout=10)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["setup"], self.setups.read_text().splitlines())
        self.assertEqual(["postgres", "pgbackrest", "restore", "--repo=2"], self.arguments.read_text().splitlines())
        # No TLS files, client authentication or background jobs.
        self.assertFalse(self.installs.exists())
        self.assertFalse(self.hba.exists())
        self.assertFalse(self.role.exists())

        # A restore stops at a repository it cannot read the settings for.
        self.environment["SETUP_STATUS"] = "1"
        self.arguments.unlink()
        result = subprocess.run(["sh", str(self.script), "pgbackrest", "restore", "--repo=2"],
                                env=self.environment, text=True, capture_output=True, timeout=10)
        self.assertEqual(1, result.returncode)
        self.assertFalse(self.arguments.exists())

    def test_required_tls_refuses_missing_files_instead_of_starting_plaintext(self):
        self.environment["POSTGRES_TLS_REQUIRED"] = "true"
        result = self.start()
        self.assertNotEqual(0, result.returncode)
        self.assertIn("TLS needs both a certificate and a private key", result.stderr)
        self.assertFalse(self.arguments.exists())

    def test_partial_empty_directory_and_dangling_secrets_are_refused(self):
        for name in ("postgres_tls_cert", "postgres_tls_key"):
            for kind in ("missing", "empty", "directory", "dangling"):
                with self.subTest(name=name, kind=kind):
                    for path in self.secrets.iterdir():
                        if path.is_dir():
                            path.rmdir()
                        else:
                            path.unlink()
                    for filename in ("postgres_tls_cert", "postgres_tls_key"):
                        if filename != name:
                            (self.secrets / filename).write_text("fixture")
                    path = self.secrets / name
                    if kind == "empty":
                        path.touch()
                    elif kind == "directory":
                        path.mkdir()
                    elif kind == "dangling":
                        path.symlink_to(self.root / "absent")
                    result = self.start()
                    self.assertNotEqual(0, result.returncode)
                    self.assertIn("TLS needs both a certificate and a private key", result.stderr)
                    self.assertFalse(self.arguments.exists())

    def test_valid_pair_sets_tls_minimum_and_copies_with_private_ownership_and_mode(self):
        for name in ("postgres_tls_cert", "postgres_tls_key"):
            (self.secrets / name).write_text(name)
        result = self.start()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([
            "postgres", "-c", "shared_buffers=32MB", "-c", "ssl=on",
            "-c", f"ssl_cert_file={self.tls}/server.crt",
            "-c", f"ssl_key_file={self.tls}/server.key",
            "-c", "ssl_min_protocol_version=TLSv1.2",
        ], self.arguments.read_text().splitlines())
        calls = [json.loads(line) for line in self.installs.read_text().splitlines()]
        for call, mode in zip(calls, ("0700", "0644", "0600")):
            self.assertEqual("postgres", call[call.index("-o") + 1])
            self.assertEqual("postgres", call[call.index("-g") + 1])
            self.assertEqual(mode, call[call.index("-m") + 1])
        self.assertEqual(0o600, (self.tls / "server.key").stat().st_mode & 0o777)
        self.assertEqual("postgres_tls_key", (self.tls / "server.key").read_text())
        self.assertEqual("postgres_tls_key", (self.secrets / "postgres_tls_key").read_text())

    def test_failed_secret_install_does_not_start_postgres(self):
        for name in ("postgres_tls_cert", "postgres_tls_key"):
            (self.secrets / name).write_text(name)
        (self.root / "bin" / "install").write_text("#!/bin/sh\nexit 73\n")
        self.assertEqual(73, self.start().returncode)
        self.assertFalse(self.arguments.exists())

    def test_existing_regular_log_is_preserved(self):
        log = self.logs / "postgresql.log"
        log.write_text("existing log\n")
        self.assertEqual(0, self.start().returncode)
        self.assertEqual("existing log\n", log.read_text())

    def test_log_link_or_special_file_is_refused_before_tls_or_entrypoint(self):
        log = self.logs / "postgresql.log"
        for kind in ("link", "fifo"):
            with self.subTest(kind=kind):
                if kind == "link":
                    log.symlink_to(self.root / "absent")
                else:
                    os.mkfifo(log)
                result = self.start()
                self.assertNotEqual(0, result.returncode)
                self.assertIn("active log must be a regular file", result.stderr)
                self.assertFalse(self.arguments.exists())
                log.unlink()


@unittest.skipUnless(os.name == "posix", "Requires a POSIX shell")
class SharedHelpersTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="robin-postgres-lib-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.secrets = self.root / "secrets"
        self.secrets.mkdir()
        self.config = self.root / "conf.d"
        self.sleeps = self.root / "sleeps"
        tools = self.root / "bin"
        tools.mkdir()
        (tools / "install").write_text(INSTALL_WITHOUT_OWNER)
        (tools / "install").chmod(0o700)
        self.lib = suite_lib(self.root, ("/run/secrets", self.secrets), ("/etc/pgbackrest/conf.d", self.config),
                             ('sleep "$delay"', 'echo "$delay" >> "$SLEEPS"'))
        self.environment = {key: value for key, value in os.environ.items() if not key.startswith("PGBACKREST_")}
        self.environment.update({"PATH": str(tools) + ":" + os.environ["PATH"], "SLEEPS": str(self.sleeps)})

    def call(self, *command):
        return subprocess.run(["sh", "-c", f'. "{self.lib}"; "$@"', "sh", *command], env=self.environment,
                              text=True, capture_output=True, timeout=10)

    def enable_s3(self):
        self.environment["PGBACKREST_REPO2_TYPE"] = "s3"
        (self.secrets / "postgres_backup_s3").write_text("[global]\nrepo2-s3-key=key\nrepo2-cipher-pass=pass\n")
        (self.secrets / "postgres_backup_s3_ca").write_text("-----BEGIN CERTIFICATE-----\n")

    def test_secrets_must_be_non_empty_regular_files(self):
        (self.secrets / "file").write_text("value")
        (self.secrets / "empty").touch()
        (self.secrets / "directory").mkdir()
        (self.secrets / "dangling").symlink_to(self.root / "absent")
        self.assertEqual(0, self.call("check_secret", "file").returncode)
        for name in ("empty", "directory", "dangling", "absent"):
            with self.subTest(name=name):
                result = self.call("check_secret", name)
                self.assertEqual(1, result.returncode)
                self.assertIn(f"ERROR: {self.secrets}/{name} must be a non-empty regular file", result.stderr)
                self.assertEqual(name != "absent", self.call("has_secret", name).returncode == 0)

    def test_without_s3_nothing_is_installed(self):
        self.assertEqual(0, self.call("pgbackrest_setup").returncode)
        self.assertFalse(self.config.exists())

    def test_s3_settings_are_readable_only_by_their_owner_and_the_local_repository_gets_none(self):
        self.enable_s3()
        result = self.call("pgbackrest_setup")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([], list((self.config / "local").iterdir()))
        installed = self.config / "s3.conf"
        self.assertEqual("[global]\nrepo2-s3-key=key\nrepo2-cipher-pass=pass\n", installed.read_text())
        self.assertEqual(0o600, installed.stat().st_mode & 0o777)
        self.assertEqual(0o700, self.config.stat().st_mode & 0o777)
        self.assertEqual("-----BEGIN CERTIFICATE-----\n", (self.config / "s3-ca.crt").read_text())
        self.assertEqual(0o644, (self.config / "s3-ca.crt").stat().st_mode & 0o777)
        # Only a CA given makes pgBackRest trust it alone.
        ca_setting = self.config / "s3-ca.conf"
        self.assertEqual(f"[global]\nrepo2-storage-ca-file={self.config}/s3-ca.crt\n", ca_setting.read_text())

    def test_an_empty_or_absent_s3_ca_trusts_the_image_s_cas(self):
        for kind in ("empty", "absent"):
            with self.subTest(kind=kind):
                shutil.rmtree(self.config, ignore_errors=True)
                self.enable_s3()
                ca = self.secrets / "postgres_backup_s3_ca"
                ca.unlink()
                if kind == "empty":
                    ca.touch()
                for server in ((), ("--server",)):
                    result = self.call("pgbackrest_setup", *server)
                    self.assertEqual((0, ""), (result.returncode, result.stderr))
                    self.assertTrue((self.config / "s3.conf").is_file())
                    self.assertFalse((self.config / "s3-ca.crt").exists())
                    self.assertFalse((self.config / "s3-ca.conf").exists())

    def test_unusable_s3_settings_stop_a_command_but_not_a_server(self):
        for name, kinds, message in (
                ("postgres_backup_s3", ("empty", "directory", "dangling"), "must be a non-empty regular file"),
                ("postgres_backup_s3_ca", ("not PEM", "directory", "dangling"),
                 "must be empty, to trust the image's CAs, or hold PEM certificates")):
            for kind in kinds:
                with self.subTest(name=name, kind=kind):
                    shutil.rmtree(self.config, ignore_errors=True)
                    shutil.rmtree(self.secrets)
                    self.secrets.mkdir()
                    self.enable_s3()
                    secret = self.secrets / name
                    secret.unlink()
                    if kind == "empty":
                        secret.touch()
                    elif kind == "not PEM":
                        secret.write_text("DER or a path, not a certificate\n")
                    elif kind == "directory":
                        secret.mkdir()
                    else:
                        secret.symlink_to(self.root / "absent")
                    result = self.call("pgbackrest_setup")
                    self.assertEqual(1, result.returncode)
                    self.assertIn(f"{name} {message}", result.stderr)
                    self.assertFalse((self.config / "s3.conf").exists())
                    result = self.call("pgbackrest_setup", "--server")
                    self.assertEqual(0, result.returncode)
                    self.assertIn("PostgreSQL starts without the S3 repository's settings", result.stderr)
                    # The local repository is archived to either way.
                    self.assertTrue((self.config / "local").is_dir())

    def test_sizes_are_digits_and_a_unit(self):
        for size, kilobytes in (("512MB", 524288), ("4GB", 4194304), ("4gb", 4194304), ("2TB", 2147483648)):
            with self.subTest(size=size):
                result = self.call("size_kb", size)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(str(kilobytes), result.stdout.strip())
        for size in ("1.5GB", "xGB", "GB", "08GB", "0GB", "4G", "4 GB", "-1GB", "4KB", "123456789GB", ""):
            with self.subTest(size=size):
                result = self.call("size_kb", size)
                self.assertEqual(1, result.returncode)
                self.assertEqual(("", ""), (result.stdout, result.stderr))

    def test_a_supervised_job_starts_again_with_growing_delays_until_it_succeeds(self):
        runs = self.root / "runs"
        job = self.root / "job.sh"
        job.write_text(f'echo run >> "{runs}"\n[ "$(wc -l < "{runs}")" -ge 4 ]\n')
        result = self.call("supervise", "job.sh", "sh", str(job))
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(4, len(runs.read_text().splitlines()))
        self.assertEqual(["5", "10", "20"], self.sleeps.read_text().splitlines())
        self.assertIn("WARNING: job.sh stopped with status 1; starting it again in 5 seconds", result.stderr)
        self.assertEqual(3, result.stderr.count("job.sh stopped"))


# Records each pgBackRest call's arguments and repository settings; fails while $FAIL names a repository it sees.
PGBACKREST_STUB = """#!/usr/bin/env python3
import json, os, sys
settings = {key: value for key, value in os.environ.items()
            if key.startswith("PGBACKREST_REPO") or key == "PGBACKREST_ARCHIVE_PUSH_QUEUE_MAX"}
with open(os.environ["CALLS"], "a") as calls:
    calls.write(json.dumps({"args": sys.argv[1:], "settings": settings}) + "\\n")
fail = os.environ.get("FAIL", "")
if fail and fail in json.dumps(settings):
    sys.stderr.write("ERROR: [103]: unable to find a valid repository\\n")
    sys.exit(103)
"""


@unittest.skipUnless(os.name == "posix", "Requires a POSIX shell")
class ArchivePushTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="robin-postgres-archive-push-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.queue = self.root / "queue"
        self.queue.mkdir()
        self.wal = self.root / "pg_wal" / "000000010000000000000003"
        self.wal.parent.mkdir()
        self.wal.write_bytes(b"w" * 4096)
        self.calls = self.root / "calls"
        tools = self.root / "bin"
        tools.mkdir()
        (tools / "pgbackrest").write_text(PGBACKREST_STUB)
        (tools / "pgbackrest").chmod(0o700)
        source = (SUITE / "etc" / "postgres" / "pgbackrest-archive-push.sh").read_text()
        source = source.replace("/etc/postgresql/suite-lib.sh", str(suite_lib(self.root)))
        self.script = self.root / "archive-push.sh"
        self.gap = self.root / "archive-gap"
        source = source.replace("/var/lib/postgresql/pgbackrest-archive-gap", str(self.gap))
        self.script.write_text(source.replace("/var/lib/postgresql/pgbackrest-s3-queue", str(self.queue)))
        self.environment = {key: value for key, value in os.environ.items()
                            if not key.startswith(("PGBACKREST_", "POSTGRES_S3_"))}
        self.environment.update({"PATH": str(tools) + ":" + os.environ["PATH"], "CALLS": str(self.calls),
                                 "PGBACKREST_REPO1_PATH": "/var/lib/pgbackrest",
                                 "PGBACKREST_ARCHIVE_PUSH_QUEUE_MAX": "4GB"})

    def enable_s3(self):
        self.environment.update({"PGBACKREST_REPO2_TYPE": "s3", "PGBACKREST_REPO2_PATH": "/robin",
                                 "PGBACKREST_REPO2_S3_BUCKET": "robin-backups"})

    def push(self):
        result = subprocess.run(["sh", str(self.script), str(self.wal)], env=self.environment, text=True,
                                capture_output=True, timeout=10)
        calls = [json.loads(line) for line in self.calls.read_text().splitlines()] if self.calls.exists() else []
        return result, calls

    def test_without_s3_pgbackrest_archives_to_its_repository(self):
        result, [call] = self.push()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["archive-push", str(self.wal)], call["args"])
        self.assertEqual([], list(self.queue.iterdir()))
        self.assertFalse(self.gap.exists())

    def test_with_s3_the_local_repository_alone_is_pushed_and_the_segment_queued(self):
        self.enable_s3()
        result, [call] = self.push()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["--config-include-path=/etc/pgbackrest/conf.d/local", "archive-push", str(self.wal)],
                         call["args"])
        self.assertEqual({"PGBACKREST_REPO1_PATH": "/var/lib/pgbackrest",
                          "PGBACKREST_ARCHIVE_PUSH_QUEUE_MAX": "4GB"}, call["settings"])
        self.assertEqual(["000000010000000000000003"], [path.name for path in self.queue.iterdir()])
        self.assertEqual(self.wal.read_bytes(), (self.queue / self.wal.name).read_bytes())

    def test_a_failed_local_push_is_retried_by_postgresql_and_queues_nothing(self):
        self.enable_s3()
        self.environment["FAIL"] = "/var/lib/pgbackrest"
        result, _ = self.push()
        self.assertEqual(103, result.returncode)
        self.assertEqual([], list(self.queue.iterdir()))

    def test_wal_dropped_from_the_archive_leaves_a_lasting_record(self):
        stub = self.root / "bin" / "pgbackrest"
        original = stub.read_text()
        for s3 in (False, True):
            with self.subTest(s3=s3):
                if s3:
                    self.enable_s3()
                    self.gap.unlink()
                # pgBackRest reports success for a segment it leaves out.
                stub.write_text("#!/bin/sh\necho \"P00   WARN: dropped WAL file '${2##*/}' because archive queue exceeded 4GB\"\n")
                for name in ("000000010000000000000003", "000000010000000000000004"):
                    self.wal = self.wal.parent / name
                    self.wal.write_bytes(b"w")
                    result, _ = self.push()
                    self.assertEqual(0, result.returncode, result.stderr)
                    self.assertIn("dropped WAL file", result.stderr)
                    self.assertIn("point-in-time recovery cannot cross", result.stderr)
                # An archive that works again does not close the gap.
                stub.write_text(original)
                self.assertEqual(0, self.push()[0].returncode)
                self.assertRegex(self.gap.read_text(), r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ 000000010000000000000003 was")
                self.assertEqual(1, len(self.gap.read_text().splitlines()))

    def test_a_gap_record_a_full_volume_left_empty_is_written_by_the_next_drop(self):
        (self.root / "bin" / "pgbackrest").write_text("#!/bin/sh\necho 'dropped WAL file'\n")
        self.gap.write_text("")
        for _ in range(2):
            self.assertEqual(0, self.push()[0].returncode)
            self.assertRegex(self.gap.read_text(), r"Z 000000010000000000000003 was left out .* before it\n$")
            self.assertEqual(1, len(self.gap.read_text().splitlines()))

    def test_a_full_queue_leaves_the_segment_out_of_the_s3_copy_only(self):
        self.enable_s3()
        self.environment["POSTGRES_S3_QUEUE_MAX"] = "1MB"
        (self.queue / "000000010000000000000002").write_bytes(b"q" * 1024 * 1024)
        result, calls = self.push()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(1, len(calls))
        self.assertIn("dropped 000000010000000000000003 from the S3 copy", result.stderr)
        self.assertEqual(["000000010000000000000002"], [path.name for path in self.queue.iterdir()])

    def test_an_unreadable_limit_falls_back_to_four_gigabytes(self):
        # The entrypoint reports it at start; a shell arithmetic error must never fail archive_command.
        self.enable_s3()
        for limit in ("lots", "1.5GB", "xGB", "08GB", "99999999999999999999TB"):
            with self.subTest(limit=limit):
                for path in self.queue.iterdir():
                    path.unlink()
                self.environment["POSTGRES_S3_QUEUE_MAX"] = limit
                result, _ = self.push()
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual("", result.stderr)
                self.assertEqual(["000000010000000000000003"], [path.name for path in self.queue.iterdir()])
        # Not 1MB: a queue of 4MB still takes the segment.
        (self.queue / "000000010000000000000002").write_bytes(b"q" * 4 * 1024 * 1024)
        self.environment["POSTGRES_S3_QUEUE_MAX"] = "1.5MB"
        self.wal = self.wal.parent / "000000010000000000000004"
        self.wal.write_bytes(b"w")
        result, _ = self.push()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("000000010000000000000004", [path.name for path in self.queue.iterdir()])

    def test_nothing_after_the_local_push_fails_archive_command(self):
        self.enable_s3()
        self.queue.rmdir()
        result, [call] = self.push()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("dropped 000000010000000000000003 from the S3 copy: it could not be queued", result.stderr)
        self.assertFalse(self.queue.exists())


@unittest.skipUnless(os.name == "posix", "Requires a POSIX shell")
class ArchiveS3Test(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="robin-postgres-archive-s3-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.queue = self.root / "queue"
        self.queue.mkdir()
        for segment in ("000000010000000000000004", "000000010000000000000003", ".000000010000000000000005"):
            (self.queue / segment).write_text(segment)
        self.calls = self.root / "calls"
        tools = self.root / "bin"
        tools.mkdir()
        (tools / "pgbackrest").write_text(PGBACKREST_STUB)
        (tools / "pgbackrest").chmod(0o700)
        source = (SUITE / "etc" / "postgres" / "pgbackrest-archive-s3.sh").read_text()
        source = source.replace("/var/lib/postgresql/pgbackrest-s3-queue", str(self.queue))
        source = source.replace("/etc/postgresql/suite-lib.sh", str(suite_lib(self.root)))
        self.script = self.root / "archive-s3.sh"
        self.script.write_text(source.replace("sleep 5", "sleep 0.2"))
        self.environment = {key: value for key, value in os.environ.items() if not key.startswith("PGBACKREST_")}
        self.environment.update({"PATH": str(tools) + ":" + os.environ["PATH"], "CALLS": str(self.calls),
                                 "PGBACKREST_REPO1_PATH": "/var/lib/pgbackrest",
                                 "PGBACKREST_REPO1_RETENTION_FULL": "2",
                                 "PGBACKREST_ARCHIVE_PUSH_QUEUE_MAX": "4GB",
                                 "PGBACKREST_REPO2_TYPE": "s3", "PGBACKREST_REPO2_PATH": "/robin"})

    def ship(self, seconds=2):
        process = subprocess.Popen(["sh", str(self.script)], env=self.environment, text=True,
                                   stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        time.sleep(seconds)
        process.kill()
        stdout, stderr = process.communicate(timeout=10)
        calls = [json.loads(line) for line in self.calls.read_text().splitlines()] if self.calls.exists() else []
        return stdout, stderr, calls

    def test_queued_wal_goes_to_the_s3_repository_alone_oldest_first(self):
        _, stderr, calls = self.ship()
        self.assertEqual("", stderr)
        self.assertEqual([[f"{self.queue}/000000010000000000000003"], [f"{self.queue}/000000010000000000000004"]],
                         [call["args"][-1:] for call in calls])
        for call in calls:
            # The S3 repository alone, without the local repository, the package's
            # configuration naming its path, or its queue limit.
            self.assertEqual(["--no-config", "--config-include-path=/etc/pgbackrest/conf.d",
                              "--lock-path=/tmp/pgbackrest-s3", "archive-push"], call["args"][:-1])
            self.assertEqual({"PGBACKREST_REPO2_TYPE": "s3", "PGBACKREST_REPO2_PATH": "/robin"}, call["settings"])
        # A copy still being written is left alone.
        self.assertEqual([".000000010000000000000005"], [path.name for path in self.queue.iterdir()])

    def test_an_unreachable_s3_repository_keeps_the_queue_and_reports_why(self):
        self.environment["FAIL"] = "/robin"
        _, stderr, calls = self.ship()
        self.assertGreater(len(calls), 1)
        # Retried oldest first, and reported once in five failures.
        self.assertEqual({f"{self.queue}/000000010000000000000003"}, {call["args"][-1] for call in calls})
        self.assertIn("Cannot push 000000010000000000000003 to the S3 repository; 2 WAL files wait", stderr)
        self.assertIn("unable to find a valid repository", stderr)
        self.assertEqual((len(calls) + 4) // 5, stderr.count("Cannot push"))
        self.assertEqual(3, len(list(self.queue.iterdir())))


@unittest.skipUnless(os.name == "posix", "Requires a POSIX shell")
class StandbyStartTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="robin-postgres-standby-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.secrets = self.root / "secrets"
        self.secrets.mkdir()
        (self.secrets / "postgres_replication_password").write_text("replication-password")
        (self.root / "log").mkdir()
        self.home = self.root / "postgresql"
        # A standby's data directory, so the script starts it without copying.
        self.data = self.home / "data"
        self.data.mkdir(parents=True)
        (self.data / "PG_VERSION").write_text("18\n")
        (self.data / "standby.signal").write_text("")
        self.arguments = self.root / "arguments"
        self.hba = self.root / "hba"
        self.commands = self.root / "commands"
        tools = self.root / "bin"
        tools.mkdir()
        (tools / "chown").write_text("#!/bin/sh\nexit 0\n")
        (tools / "hba").write_text('#!/bin/sh\nprintf "%s\\n" "$@" > "$HBA_CALLS"\n')
        # Every command the fill runs logs its arguments, to show no secret is among them.
        (tools / "gosu").write_text('#!/bin/sh\nshift\nexec "$@"\n')
        (tools / "psql").write_text('#!/bin/sh\nprintf "%s " psql "$@" >> "$COMMANDS"\necho >> "$COMMANDS"\n'
                                    'count=$(grep -c "^psql" "$COMMANDS")\n'
                                    'if [ "$count" -le "${PSQL_FAILURES:-0}" ]; then\n'
                                    '    echo "FATAL:  password authentication failed for user \\"replicator\\"" >&2\n'
                                    '    exit 2\nfi\n'
                                    'if [ "$count" -le "${PSQL_SLOTLESS:-0}" ]; then echo "||"; exit 0; fi\n'
                                    'echo "physical||"\n')
        (tools / "pg_basebackup").write_text('#!/bin/sh\nprintf "%s " pg_basebackup "$@" >> "$COMMANDS"\n'
                                             'echo "PGPASSFILE=$PGPASSFILE" >> "$COMMANDS"\n'
                                             'while [ "$1" != -D ]; do shift; done\n'
                                             'mkdir -p "$2"\necho 18 > "$2/PG_VERSION"\n')
        (tools / "install").write_text(INSTALL_WITHOUT_OWNER)
        entrypoint = tools / "entrypoint"
        entrypoint.write_text('#!/bin/sh\nprintf "%s\\n" "$@" > "$ARGUMENTS"\n')
        for path in tools.iterdir():
            path.chmod(0o700)
        source = (SUITE / "etc" / "postgres" / "standby.sh").read_text()
        for original, replacement in (
            ("/run/secrets", self.secrets), ("/var/log", self.root / "log"),
            ("/var/lib/postgresql", self.home), ("/etc/postgresql/primary-ca.crt", self.root / "primary-ca.crt"),
            ("/usr/local/bin/docker-entrypoint.sh", entrypoint),
            ("/etc/postgresql/suite-lib.sh", suite_lib(self.root, ("/run/secrets", self.secrets),
                                                       ("/etc/pgbackrest/conf.d", self.root / "conf.d"))),
            ("/etc/postgresql/suite-hba.sh", tools / "hba"), ("sleep 5", "sleep 0"),
        ):
            source = source.replace(original, str(replacement))
        self.script = self.root / "standby.sh"
        self.script.write_text(source)
        self.environment = {**os.environ, "PATH": str(tools) + ":" + os.environ["PATH"], "PGDATA": str(self.data),
                            "ARGUMENTS": str(self.arguments), "HBA_CALLS": str(self.hba),
                            "COMMANDS": str(self.commands)}
        for name in ("PGSSLMODE", "PGSSLROOTCERT", "POSTGRES_PRIMARY_HOST", "PGBACKREST_REPO2_TYPE"):
            self.environment.pop(name, None)

    def conninfo(self):
        result = subprocess.run(["sh", str(self.script)], env=self.environment, text=True, capture_output=True,
                                timeout=10)
        self.assertEqual(0, result.returncode, result.stderr)
        return next(argument.split("=", 1)[1] for argument in self.arguments.read_text().splitlines()
                    if argument.startswith("primary_conninfo="))

    def test_local_standby_prefers_tls_without_requiring_it(self):
        conninfo = self.conninfo()
        arguments = self.arguments.read_text().splitlines()
        self.assertIn("archive_mode=on", arguments)
        self.assertIn("archive_command=pgbackrest archive-push %p", arguments)
        self.assertIn("host=postgres-backend ", conninfo)
        self.assertTrue(conninfo.endswith(" sslmode=prefer"), conninfo)
        self.assertEqual(["/etc/postgresql/suite-hba.conf", "false"], self.hba.read_text().splitlines())
        # A standby that runs already contacts the primary only by streaming.
        self.assertFalse(self.commands.exists())

    def fill(self):
        shutil.rmtree(self.data)
        result = subprocess.run(["sh", str(self.script)], env=self.environment, text=True, capture_output=True,
                                timeout=10)
        self.assertEqual(0, result.returncode, result.stderr)
        return result

    def test_empty_standby_is_filled_as_replicator_with_no_secret_in_any_command(self):
        self.fill()
        commands = self.commands.read_text()
        self.assertIn("user=replicator replication=true", commands)
        self.assertIn("READ_REPLICATION_SLOT suite_standby", commands)
        self.assertIn("pg_basebackup -h postgres-backend -U replicator", commands)
        self.assertIn("-S suite_standby", commands)
        self.assertIn(f"PGPASSFILE={self.home / '.pgpass-replication'}", commands)
        self.assertNotIn("replication-password", commands)
        self.assertNotIn("-U postgres", commands)
        self.assertTrue((self.data / "standby.signal").exists())
        self.assertEqual("*:*:*:replicator:replication-password\n",
                         (self.home / ".pgpass-replication").read_text())

    def test_the_password_file_is_private_from_the_start(self):
        # Written under umask 077, not made private after it is written.
        (self.root / "bin" / "chmod").write_text("#!/bin/sh\nexit 0\n")
        (self.root / "bin" / "chmod").chmod(0o700)
        self.conninfo()
        self.assertEqual(0o600, (self.home / ".pgpass-replication").stat().st_mode & 0o777)

    def test_a_replication_password_that_is_not_a_non_empty_file_is_refused(self):
        secret = self.secrets / "postgres_replication_password"
        for kind in ("empty", "directory", "missing"):
            with self.subTest(kind=kind):
                if secret.is_dir():
                    secret.rmdir()
                elif secret.exists():
                    secret.unlink()
                if kind == "empty":
                    secret.touch()
                elif kind == "directory":
                    (secret / "nested").mkdir(parents=True)
                result = subprocess.run(["sh", str(self.script)], env=self.environment, text=True,
                                        capture_output=True, timeout=10)
                self.assertEqual(1, result.returncode)
                self.assertIn("postgres_replication_password must be a non-empty regular file", result.stderr)
                self.assertFalse(self.arguments.exists())
                if kind == "directory":
                    (secret / "nested").rmdir()

    def test_unusable_s3_settings_do_not_stop_the_standby(self):
        self.environment["PGBACKREST_REPO2_TYPE"] = "s3"
        (self.secrets / "postgres_backup_s3").write_text("")
        (self.secrets / "postgres_backup_s3_ca").write_text("-----BEGIN CERTIFICATE-----\n")
        result = subprocess.run(["sh", str(self.script)], env=self.environment, text=True, capture_output=True,
                                timeout=10)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("PostgreSQL starts without the S3 repository's settings", result.stderr)
        self.assertTrue(self.arguments.exists())

    def test_waiting_for_the_primary_reports_why(self):
        self.environment.update({"PSQL_FAILURES": "2", "PSQL_SLOTLESS": "7"})
        result = self.fill()
        # The first failure, and then one every six attempts, is reported.
        self.assertIn('Waiting for postgres-backend: FATAL:  password authentication failed for user "replicator"',
                      result.stderr)
        self.assertIn("Waiting for postgres-backend: postgres-backend has no replication slot suite_standby yet",
                      result.stderr)
        self.assertEqual(2, result.stderr.count("Waiting for"))

    def test_remote_standby_verifies_the_primary_against_its_ca(self):
        (self.secrets / "postgres_primary_ca").write_text("-----BEGIN CERTIFICATE-----\n")
        self.environment.update({"PGSSLMODE": "verify-full", "POSTGRES_PRIMARY_HOST": "db1.example.test"})
        conninfo = self.conninfo()
        self.assertIn("host=db1.example.test ", conninfo)
        self.assertTrue(conninfo.endswith(f" sslmode=verify-full sslrootcert={self.root / 'primary-ca.crt'}"),
                        conninfo)
        self.assertEqual("-----BEGIN CERTIFICATE-----\n", (self.root / "primary-ca.crt").read_text())

    def test_empty_ca_secret_is_refused(self):
        (self.secrets / "postgres_primary_ca").write_text("")
        result = subprocess.run(["sh", str(self.script)], env=self.environment, text=True, capture_output=True,
                                timeout=10)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("postgres_primary_ca must be a non-empty regular file", result.stderr)
        self.assertFalse(self.arguments.exists())


@unittest.skipUnless(os.name == "posix", "Requires a POSIX shell")
class ClientAuthenticationTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="robin-postgres-hba-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        # Docker's gateways, in the kernel's route tables' formats.
        (self.root / "route").write_text(
            "Iface\tDestination\tGateway \tFlags\tRefCnt\tUse\tMetric\tMask\t\tMTU\tWindow\tIRTT\n"
            "eth0\t00000000\t010012AC\t0003\t0\t0\t0\t00000000\t0\t0\t0\n"
            "eth0\t000012AC\t00000000\t0001\t0\t0\t0\t0000FFFF\t0\t0\t0\n")
        (self.root / "ipv6_route").write_text(
            "fd000000000000000000000000000000 40 00000000000000000000000000000000 00 "
            "00000000000000000000000000000000 00000100 00000001 00000000 00000001 eth0\n"
            "00000000000000000000000000000000 00 00000000000000000000000000000000 00 "
            "fd000000000000000000000000000001 00000400 00000001 00000000 00000003 eth0\n"
            "00000000000000000000000000000000 00 00000000000000000000000000000000 00 "
            "00000000000000000000000000000000 ffffffff 00000001 00000000 00200200 lo\n")
        source = (SUITE / "etc" / "postgres" / "hba.sh").read_text()
        source = source.replace("/proc/net/route", str(self.root / "route"))
        source = source.replace("/proc/net/ipv6_route", str(self.root / "ipv6_route"))
        self.script = self.root / "hba.sh"
        self.script.write_text(source)

    def rules(self, tls):
        output = self.root / "pg_hba.conf"
        environment = {key: value for key, value in os.environ.items() if key != "POSTGRES_USER"}
        subprocess.run(["sh", str(self.script), str(output), tls], env=environment, check=True, timeout=10)
        self.assertEqual(0o644, output.stat().st_mode & 0o777)
        return [line.split() for line in output.read_text().splitlines() if not line.startswith("#")]

    def test_without_tls_other_hosts_cannot_replicate_and_the_superuser_uses_the_socket(self):
        rules = self.rules("false")
        self.assertEqual(["host", "all", "postgres", "all", "reject"], rules[6])
        self.assertEqual([["host", "replication", "all", "172.18.0.1/32", "reject"],
                          ["host", "replication", "all", "fd00:0000:0000:0000:0000:0000:0000:0001/128", "reject"],
                          ["host", "replication", "replicator", "samenet", "scram-sha-256"],
                          ["host", "all", "all", "all", "scram-sha-256"]], rules[7:])
        # Nothing but the socket and loopback is trusted.
        self.assertEqual({"local", "127.0.0.1/32", "::1/128"},
                         {rule[3] if rule[0] == "host" else "local" for rule in rules if rule[-1] == "trust"})

    def test_with_tls_other_hosts_and_replication_need_tls(self):
        rules = self.rules("true")
        self.assertEqual(["host", "all", "postgres", "all", "reject"], rules[6])
        self.assertEqual([["hostnossl", "all", "all", "172.18.0.1/32", "reject"],
                          ["hostnossl", "replication", "all", "172.18.0.1/32", "reject"],
                          ["hostnossl", "all", "all", "fd00:0000:0000:0000:0000:0000:0000:0001/128", "reject"],
                          ["hostnossl", "replication", "all", "fd00:0000:0000:0000:0000:0000:0000:0001/128", "reject"],
                          ["hostssl", "replication", "replicator", "all", "scram-sha-256"],
                          ["host", "all", "all", "samenet", "scram-sha-256"],
                          ["hostssl", "all", "all", "all", "scram-sha-256"]], rules[7:])

    def test_without_routes_only_the_gateway_rules_are_left_out(self):
        (self.root / "route").unlink()
        (self.root / "ipv6_route").unlink()
        self.assertEqual(["hostssl", "replication", "replicator", "all", "scram-sha-256"], self.rules("true")[7])


@unittest.skipUnless(os.name == "posix", "Requires a POSIX shell")
class ReplicationRoleTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="robin-postgres-replication-role-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.secrets = self.root / "secrets"
        self.secrets.mkdir()
        (self.secrets / "postgres_replication_password").write_text("replication-password")
        self.calls = self.root / "calls"
        tools = self.root / "bin"
        tools.mkdir()
        (tools / "gosu").write_text('#!/bin/sh\nshift\nexec "$@"\n')
        # Records each call's arguments, input and password variable; answers from $ANSWERS in turn.
        (tools / "psql").write_text("""#!/usr/bin/env python3
import json, os, sys
calls = os.environ["CALLS"]
count = sum(1 for _ in open(calls)) if os.path.exists(calls) else 0
with open(calls, "a") as log:
    log.write(json.dumps({"args": sys.argv[1:], "input": sys.stdin.read(),
                          "password": os.environ.get("REPLICATION_PASSWORD")}) + "\\n")
answers = json.loads(os.environ["ANSWERS"])
status, output = answers[min(count, len(answers) - 1)]
(sys.stdout if status == 0 else sys.stderr).write(output)
sys.exit(status)
""")
        for path in tools.iterdir():
            path.chmod(0o700)
        source = (SUITE / "etc" / "postgres" / "replication-role.sh").read_text()
        source = source.replace("/etc/postgresql/suite-lib.sh", str(suite_lib(self.root, ("/run/secrets", self.secrets))))
        source = source.replace("/run/secrets", str(self.secrets)).replace("sleep 5", "sleep 0")
        self.script = self.root / "replication-role.sh"
        self.script.write_text(source.replace("sleep 60", "sleep 0.1"))
        self.environment = {**os.environ, "PATH": str(tools) + ":" + os.environ["PATH"], "CALLS": str(self.calls)}
        self.environment.pop("POSTGRES_STANDBY_SLOT", None)

    def keep(self, *answers, seconds=3):
        """Runs the script, which keeps the slot until it is stopped, until it has made one more call than answers."""
        self.environment["ANSWERS"] = json.dumps(answers)
        process = subprocess.Popen(["sh", str(self.script)], env=self.environment, text=True,
                                   stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        deadline = time.monotonic() + seconds
        while process.poll() is None and time.monotonic() < deadline and (
                not self.calls.exists() or len(self.calls.read_text().splitlines()) <= len(answers)):
            time.sleep(0.05)
        process.kill()
        stdout, stderr = process.communicate(timeout=10)
        calls = [json.loads(line) for line in self.calls.read_text().splitlines()] if self.calls.exists() else []
        return process.returncode, stdout, stderr, calls

    def test_role_comes_from_the_secret_without_it_on_a_command_line_and_the_slot_is_kept(self):
        _, stdout, _, calls = self.keep((0, ""), (0, "created\n"), (0, ""))
        self.assertIn("Replication role replicator is ready", stdout)
        self.assertEqual(1, stdout.count("Created replication slot suite_standby"))
        role, slot, *again = calls
        self.assertTrue(again, "the slot is kept after it is created")
        for call in calls:
            self.assertNotIn("replication-password", " ".join(call["args"]))
            self.assertIn("slot=suite_standby", call["args"])
        self.assertEqual("replication-password", role["password"])
        self.assertIn("\\getenv password REPLICATION_PASSWORD", role["input"])
        self.assertIn("PASSWORD %L", role["input"])
        self.assertIn("SET log_statement = 'none';", role["input"])
        self.assertIsNone(slot["password"])
        self.assertIn("pg_create_physical_replication_slot(:'slot')", slot["input"])
        # Only a slot that no standby uses, and that PostgreSQL invalidated, is dropped.
        self.assertIn("NOT active AND (wal_status = 'lost' OR invalidation_reason IS NOT NULL)", slot["input"])
        self.assertIn("pg_drop_replication_slot(:'slot')", slot["input"])

    def test_an_invalidated_slot_is_created_again_and_reported(self):
        _, stdout, stderr, _ = self.keep((0, ""), (0, "\nrecreated\ncreated\n"), (0, ""))
        self.assertIn("Replication slot suite_standby was invalidated", stderr)
        self.assertEqual(1, stderr.count("was invalidated"))
        self.assertNotIn("Created replication slot", stdout)

    def test_waits_for_postgresql_and_for_promotion(self):
        status, stdout, stderr, calls = self.keep(
            *([(2, "psql: error: connection refused\n")] * 12 + [(0, "recovering\n"), (0, ""), (0, "")]), seconds=10)
        self.assertNotEqual(0, status)
        self.assertGreater(len(calls), 14)
        self.assertIn("Waiting to create the replication role: psql: error: connection refused", stderr)
        self.assertIn("Replication role replicator is ready", stdout)
        self.assertTrue(all("pg_create_physical_replication_slot" not in call["input"] for call in calls[:14]))

    def test_a_failing_slot_check_is_reported_and_retried(self):
        _, _, stderr, calls = self.keep((0, ""), (3, "ERROR:  replication slot is active\n"), (0, ""))
        self.assertIn("Cannot keep replication slot suite_standby: ERROR:  replication slot is active", stderr)
        self.assertGreater(len(calls), 2)

    def test_missing_secret_is_reported_without_stopping_postgresql(self):
        (self.secrets / "postgres_replication_password").write_text("")
        status, _, stderr, calls = self.keep((0, ""))
        # Not started again by its supervisor, which restarts only a failure.
        self.assertEqual(0, status)
        self.assertIn("The standby cannot log in to this primary", stderr)
        self.assertEqual([], calls)


@unittest.skipUnless(os.environ.get("ROBIN_SUITE_DOCKER_TEST") == "1",
                     "Opt in to isolated PostgreSQL TLS acceptance")
class PostgresTlsDockerTest(unittest.TestCase):
    def prepare(self, fixture):
        fixture.postgres()
        for name in ("ca", "untrusted"):
            run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                "-subj", f"/CN={name}", "-keyout", str(fixture.root / f"{name}.key"),
                "-out", str(fixture.root / f"{name}.crt"))
        run("openssl", "req", "-new", "-newkey", "rsa:2048", "-nodes",
            "-subj", "/CN=postgres-backend", "-keyout", str(fixture.root / "server.key"),
            "-out", str(fixture.root / "server.csr"))
        (fixture.root / "extensions").write_text("subjectAltName=DNS:postgres-backend\n")
        self.sign(fixture, 1)
        shutil.copyfile(SUITE / "postgres-entrypoint.sh", fixture.root / "start.sh")
        postgres = fixture.config["services"]["postgres"]
        postgres.update({
            "pull_policy": "never", "entrypoint": ["sh", "/fixture-start.sh"],
            "environment": {**postgres["environment"], "POSTGRES_TLS_REQUIRED": "true"},
            "tmpfs": ["/var/log", "/etc/postgresql/tls:rw,noexec,nosuid,nodev,size=1m,mode=0700"],
        })
        postgres["networks"]["backend"]["aliases"].append("wrong-host")
        postgres["volumes"].extend([
            f"{fixture.root / 'start.sh'}:/fixture-start.sh:ro",
            f"{fixture.root / 'server.crt'}:/run/secrets/postgres_tls_cert:ro",
            f"{fixture.root / 'server.key'}:/run/secrets/postgres_tls_key:ro",
            f"{fixture.root / 'ca.crt'}:/fixture-ca.crt:ro",
            f"{fixture.root / 'untrusted.crt'}:/untrusted-ca.crt:ro",
        ])

    def sign(self, fixture, serial):
        run("openssl", "x509", "-req", "-in", str(fixture.root / "server.csr"),
            "-CA", str(fixture.root / "ca.crt"), "-CAkey", str(fixture.root / "ca.key"),
            "-set_serial", str(serial), "-days", "1", "-extfile", str(fixture.root / "extensions"),
            "-out", str(fixture.root / "server.crt"))

    def connect(self, fixture, options="", sql="SELECT ssl FROM pg_stat_ssl WHERE pid=pg_backend_pid()"):
        return run(*fixture.command, "exec", "-T", "-e", f"PGPASSWORD={fixture.password}",
                   "postgres", "psql", "-X", "-At", "-v", "ON_ERROR_STOP=1",
                   "host=postgres-backend dbname=robin user=postgres connect_timeout=3 "
                   "sslmode=verify-full sslrootcert=/fixture-ca.crt " + options, "-c", sql)

    def test_verified_tls_rejects_bad_trust_and_hostname_and_survives_recreation(self):
        with DockerFixture() as fixture:
            self.prepare(fixture)
            fixture.start()
            self.assertEqual("t", self.connect(fixture).strip())
            self.assertIn(self.connect(fixture, sql="SHOW ssl_min_protocol_version").strip(),
                          ("TLSv1.2", "TLSv1.3"))
            for options, message in (
                ("sslrootcert=/untrusted-ca.crt", "certificate verify failed"),
                ("host=wrong-host", "does not match host name"),
                ("ssl_min_protocol_version=TLSv1.1 ssl_max_protocol_version=TLSv1.1", "SSL"),
            ):
                with self.subTest(options=options), self.assertRaises(subprocess.CalledProcessError) as refused:
                    self.connect(fixture, options)
                self.assertIn(message, refused.exception.stderr)
            self.assertEqual("f", self.connect(fixture, "sslmode=disable").strip())
            metadata = run(*fixture.command, "exec", "-T", "postgres", "stat", "-c", "%U:%G:%a",
                           "/etc/postgresql/tls/server.key").strip()
            self.assertEqual("postgres:postgres:600", metadata)
            fixture.sql("CREATE TABLE tls_persistence (value integer); INSERT INTO tls_persistence VALUES (42);")
            self.sign(fixture, 2)
            run(*fixture.command, "up", "-d", "--no-deps", "--force-recreate", "--wait", "postgres")
            self.assertEqual("42", self.connect(fixture, sql="SELECT value FROM tls_persistence").strip())
            self.assertEqual((fixture.root / "server.crt").read_text(),
                             run(*fixture.command, "exec", "-T", "postgres", "cat", "/etc/postgresql/tls/server.crt"))

    def test_invalid_or_mismatched_certificate_prevents_startup(self):
        for invalid in ("malformed", "mismatched"):
            with self.subTest(invalid=invalid), DockerFixture() as fixture:
                self.prepare(fixture)
                if invalid == "malformed":
                    (fixture.root / "server.crt").write_text("invalid certificate\n")
                else:
                    shutil.copyfile(fixture.root / "untrusted.key", fixture.root / "server.key")
                with self.assertRaises(RuntimeError) as refused:
                    fixture.start(wait_timeout=15)
                self.assertRegex(str(refused.exception), "could not load server certificate|key values mismatch|do not match")


if __name__ == "__main__":
    unittest.main()
