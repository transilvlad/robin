"""Regression checks for helpers used with the shell-free Robin runtime."""

import json
import os
import re
import shutil
import subprocess
import unittest
from unittest.mock import patch

from docker_fixture import DockerFixture, SUITE, run
from test_compose import bash


@unittest.skipUnless(os.name == "posix", "Linux file-backed secret ownership")
class FixtureSecretOwnershipTest(unittest.TestCase):
    def test_only_private_fixture_file_ownership_changes(self):
        with DockerFixture() as fixture:
            secret = fixture.root / "token"
            secret.write_text("fictional secret")
            secret.chmod(0o600)
            fixture.config["services"]["scanner"] = {
                "image": "fictional:fixture", "volumes": [f"{secret}:/run/secrets/token:ro"]}
            with patch("docker_fixture.os.geteuid", return_value=0), \
                    patch("docker_fixture.run", return_value="11333:11333\n"), \
                    patch("docker_fixture.os.chown") as chown:
                fixture.prepare_secret_ownership()
                chown.assert_called_once_with(secret, 11333, 11333)
            self.assertEqual(0o600, secret.stat().st_mode & 0o777)

    def test_refuses_ownership_changes_outside_fixture(self):
        with DockerFixture() as fixture:
            fixture.config["services"]["scanner"] = {
                "image": "fictional:fixture", "volumes": ["/etc/passwd:/run/secrets/token:ro"]}
            with patch("docker_fixture.os.geteuid", return_value=0), \
                    patch("docker_fixture.run", return_value="11333:11333\n"), \
                    patch("docker_fixture.os.chown") as chown:
                with self.assertRaisesRegex(ValueError, "outside a fixture"):
                    fixture.prepare_secret_ownership()
                chown.assert_not_called()


class RobinImageHeapTest(unittest.TestCase):
    def instruction(self, name):
        text = (SUITE.parent / "Dockerfile").read_text(encoding="utf-8").replace("\\\n", " ")
        return json.loads(re.search(rf"^{name}\s+(?:--\S+\s+)*(?:CMD\s+)?(\[.*\])$", text, re.M).group(1))

    def test_server_heap_follows_the_container_limit_and_stays_overridable(self):
        server = self.instruction("ENTRYPOINT")
        self.assertFalse([flag for flag in server if flag.startswith(("-Xmx", "-Xms"))],
                         "Fixed heap flags on the command line beat JAVA_TOOL_OPTIONS overrides")
        self.assertIn("-XX:MaxRAMPercentage=60", server)
        compose = (SUITE / "docker-compose.yaml").read_text(encoding="utf-8")
        self.assertIn("${JAVA_TOOL_OPTIONS:-}", compose)

    def test_health_probe_jvm_stays_small_beside_the_server(self):
        probe = self.instruction("HEALTHCHECK")
        # Command-line sizes win over any operator JAVA_TOOL_OPTIONS heap settings.
        self.assertIn("-Xmx16m", probe)
        self.assertIn("-Xms8m", probe)
        self.assertIn("-XX:+UseSerialGC", probe)


@unittest.skipUnless(os.environ.get("ROBIN_SUITE_DOCKER_TEST") == "1",
                     "Opt in to isolated Docker acceptance")
class ContainerRuntimeTest(unittest.TestCase):
    def test_storage_count_uses_shared_volumes_without_a_shell_in_robin(self):
        with DockerFixture() as fixture:
            mailbox = fixture.root / "mail"
            for recipient, count in (("alice", 2), ("bob", 1), ("unlisted", 4)):
                folder = mailbox / "example.test" / recipient / "new"
                folder.mkdir(parents=True)
                for number in range(count):
                    (folder / str(number)).write_text("fictional message")
            users = fixture.root / "users.csv"
            users.write_text("email,password\nalice@example.test,unused\nbob@example.test,unused\n"
                             "missing@example.test,unused\n")
            image = os.environ.get("ROBIN_TEST_HELPER_IMAGE", "alpine:3.23")
            fixture.config["services"]["storage"] = {
                "image": image, "pull_policy": "never", "command": ["sleep", "300"],
                "volumes": [f"{mailbox}:/mail:ro"], "networks": ["backend"],
                "mem_limit": "32m", "pids_limit": 16,
            }
            fixture.start()
            identity = run(*fixture.command, "ps", "-q", "storage").strip()
            source = (SUITE.parent / ".perf/.shared/run-test.sh").read_text()
            function = re.search(r"(?ms)^sum_local_storage_mailboxes\(\) \{.*?^\}", source)
            self.assertIsNotNone(function)
            script = fixture.root / "count.sh"
            script.write_text("#!/usr/bin/env bash\nset -euo pipefail\n"
                              'csv_rows() { tail -n +2 "$1"; }\n'
                              'BENCHMARK_USERS_CSV="$3"\nLOCAL_STORAGE_ROOT=/mail\n'
                              'LOCAL_STORAGE_INBOUND_FOLDER=new\nSTORAGE_COUNT_IMAGE="$2"\n'
                              + function.group() + '\nsum_local_storage_mailboxes "$1"\n')
            self.assertEqual("3", run(bash(), str(script), identity, image, str(users)).strip())
            self.assertEqual(7, len(list(mailbox.rglob("new/*"))))


@unittest.skipUnless(os.environ.get("ROBIN_SUITE_DOCKER_TEST") == "1"
                     and os.environ.get("ROBIN_TEST_ROBIN_IMAGE"),
                     "Requires a locally built standalone Robin image")
class StandaloneNativeStorageTest(unittest.TestCase):
    def test_distroless_runtime_loads_rocksdb_and_stores_a_message(self):
        with DockerFixture() as fixture:
            cfg = fixture.root / "cfg"
            cfg.mkdir()
            for name in ("log4j2.xml",):
                shutil.copyfile(SUITE.parent / "cfg" / name, cfg / name)
            settings = {
                "server": {"hostname": "fixture.test", "smtpPort": 25, "securePort": 0,
                           "submissionPort": 0, "auth": False, "starttls": False,
                           "rbl": {"enabled": False}, "blocklist": {"enabled": False},
                           "geoip": {"enabled": False}, "api": {"port": 8090, "authType": "none"}},
                "storage": {"enabled": True, "autoDelete": True, "localMailbox": False,
                            "path": "/usr/local/robin/store/messages", "inboundFolder": "new",
                            "rocksdb": {"enabled": True, "path": "/usr/local/robin/store/rocksdb",
                                        "inboxFolder": "Inbox"}},
                "dovecot": {"auth": False, "userLookup": False, "saveLmtp": {"enabled": False}},
                "queue": {"enabled": False},
                "relay": {"enabled": False, "outboundEnabled": False},
            }
            for name, value in settings.items():
                (cfg / (name + ".json5")).write_text(json.dumps(value))
            fixture.config["services"] = {
                "robin": {"image": os.environ["ROBIN_TEST_ROBIN_IMAGE"], "pull_policy": "never",
                          "volumes": [f"{cfg}:/usr/local/robin/cfg:ro", "storage:/usr/local/robin/store"],
                          "networks": ["backend"], "mem_limit": "768m", "pids_limit": 128},
                "probe": {"image": os.environ.get("ROBIN_TEST_PROBE_IMAGE", "python:3.13-slim"),
                          "pull_policy": "never", "command": ["sleep", "300"], "networks": ["backend"],
                          "mem_limit": "64m", "pids_limit": 16},
            }
            fixture.config["volumes"]["storage"] = {}
            fixture.start()
            result = run(*fixture.command, "exec", "-T", "probe", "python", "-", input=r'''
import json
import smtplib
import urllib.request
with smtplib.SMTP("robin", 25, timeout=20) as client:
    assert client.sendmail("bob@example.test", ["alice@example.test"],
        "From: bob@example.test\r\nTo: alice@example.test\r\n"
        "Subject: Native storage check\r\n\r\nfictional message\r\n") == {}
with urllib.request.urlopen("http://robin:8090/store-rocksdb/example.test/alice/folders/Inbox/properties") as response:
    assert json.load(response)["total"] == 1
print("stored")
''')
            self.assertEqual("stored", result.strip())


@unittest.skipUnless(os.environ.get("ROBIN_SUITE_DOCKER_TEST") == "1"
                     and os.environ.get("ROBIN_TEST_LDA_IMAGE"),
                     "Requires a locally built combined Robin/Dovecot image")
class CombinedLdaRuntimeTest(unittest.TestCase):
    def test_combined_image_delivers_smtp_to_imap_through_lda(self):
        with DockerFixture() as fixture:
            fixture.postgres()
            schema = fixture.root / "init/00-schema.sql"
            schema.write_text(schema.read_text() + """
CREATE ROLE robin LOGIN PASSWORD 'robin';
GRANT SELECT ON users, aliases, auto_aliases TO robin;
GRANT CREATE ON SCHEMA public TO robin;
ALTER TABLE users ADD COLUMN mail_location TEXT;
UPDATE users SET password='{PLAIN}fictional-password',
 home='/var/mail/vhosts/example.test/' || split_part(email,'@',1),
 mail_location='mdbox:~/mdbox';
""")
            cfg = fixture.root / "cfg"
            shutil.copytree(SUITE.parent / ".perf/robin-dovecot-lda/cfg", cfg)
            dovecot = fixture.root / "dovecot"
            shutil.copytree(SUITE.parent / ".perf/robin-dovecot/dovecot/etc", dovecot)
            (dovecot / "certs").mkdir()
            run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                "-subj", "/CN=localhost", "-keyout", str(dovecot / "certs/imap.key"),
                "-out", str(dovecot / "certs/imap.crt"))
            run("openssl", "dhparam", "-dsaparam", "-out", str(dovecot / "dh.pem"), "2048")
            fixture.config["services"]["robin"] = {
                "image": os.environ["ROBIN_TEST_LDA_IMAGE"], "pull_policy": "never",
                "volumes": [f"{cfg}:/usr/local/robin/cfg:ro", f"{dovecot}:/etc/dovecot",
                            "mail:/var/mail/vhosts", "payloads:/usr/local/robin/store"],
                "depends_on": {"postgres": {"condition": "service_healthy"}},
                "networks": ["backend"], "mem_limit": "768m", "cpus": 2, "pids_limit": 256,
            }
            fixture.config["services"]["probe"] = {
                "image": os.environ.get("ROBIN_TEST_PROBE_IMAGE", "python:3.13-slim"),
                "pull_policy": "never", "command": ["sleep", "300"], "networks": ["backend"],
                "mem_limit": "64m", "pids_limit": 16,
            }
            fixture.config["volumes"].update({"mail": {}, "payloads": {}})
            fixture.start(wait_timeout=180)
            run(*fixture.command, "exec", "-T", "robin", "/usr/bin/java", "-cp",
                "/usr/local/robin/robin.jar:/usr/local/robin/lib/*",
                "com.mimecast.robin.Main", "--health", "/usr/local/robin/cfg/")
            result = run(*fixture.command, "exec", "-T", "probe", "python", "-", input=r'''
import imaplib
import smtplib
import time
with smtplib.SMTP("robin", 25, timeout=20) as client:
    assert client.sendmail("bob@example.test", ["alice@example.test"],
        "From: bob@example.test\r\nTo: alice@example.test\r\n"
        "Subject: Fictional combined LDA check\r\n\r\nfixture body\r\n") == {}
with imaplib.IMAP4("robin", 143, timeout=20) as client:
    assert client.login("alice@example.test", "fictional-password")[0] == "OK"
    for _ in range(40):
        client.select("INBOX")
        status, messages = client.search(None, "SUBJECT", '"Fictional combined LDA check"')
        if status == "OK" and messages[0]:
            break
        time.sleep(0.25)
    assert status == "OK" and messages[0], "Accepted mail missing from IMAP"
print("delivered")
''')
            self.assertEqual("delivered", result.strip())
            health = json.loads(run("docker", "image", "inspect", "--format",
                                    "{{json .Config.Healthcheck.Test}}", os.environ["ROBIN_TEST_LDA_IMAGE"]))
            self.assertEqual("CMD", health[0])
            run(*fixture.command, "exec", "-T", "robin", *health[1:])
            # Keep the isolated supervisor from restarting Dovecot during this check.
            run(*fixture.command, "exec", "-T", "robin", "/bin/sh", "-ec", "kill -STOP 1")
            try:
                run(*fixture.command, "exec", "-T", "robin", "/usr/sbin/dovecot", "stop")
                with self.assertRaises(subprocess.CalledProcessError):
                    run(*fixture.command, "exec", "-T", "robin", *health[1:])
            finally:
                run(*fixture.command, "exec", "-T", "robin", "/bin/sh", "-ec", "kill -CONT 1")
