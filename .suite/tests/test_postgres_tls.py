import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from docker_fixture import DockerFixture, SUITE, run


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
        for path in tools.iterdir():
            path.chmod(0o700)
        source = (SUITE / "postgres-entrypoint.sh").read_text()
        for original, replacement in (
            ("/var/log", self.logs), ("/run/secrets", self.secrets),
            ("/etc/postgresql/tls", self.tls), ("/var/lib/pgbackrest", self.repository),
            ("/usr/local/bin/docker-entrypoint.sh", entrypoint),
        ):
            source = source.replace(original, str(replacement))
        self.script = self.root / "start.sh"
        self.script.write_text(source)
        self.environment = {**os.environ, "PATH": str(tools) + ":" + os.environ["PATH"],
                            "ARGUMENTS": str(self.arguments), "INSTALL_CALLS": str(self.installs)}
        for name in ("POSTGRES_TLS_REQUIRED", "POSTGRES_WAL_ARCHIVE", "POSTGRES_ARCHIVE_TIMEOUT",
                     "POSTGRES_MAX_SLOT_WAL_KEEP_SIZE"):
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
        self.assertEqual(["postgres", "-c", "shared_buffers=32MB",
                          "-c", "hba_file=/etc/postgresql/suite-hba.conf",
                          "-c", "archive_mode=on",
                          "-c", "archive_command=pgbackrest archive-push %p",
                          "-c", "archive_timeout=60",
                          "-c", "max_slot_wal_keep_size=8GB"],
                         self.arguments.read_text().splitlines())

        self.environment["POSTGRES_ARCHIVE_TIMEOUT"] = "30"
        self.environment["POSTGRES_MAX_SLOT_WAL_KEEP_SIZE"] = "20GB"
        self.assertEqual(0, self.start().returncode)
        arguments = self.arguments.read_text().splitlines()
        self.assertIn("archive_timeout=30", arguments)
        self.assertIn("max_slot_wal_keep_size=20GB", arguments)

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
