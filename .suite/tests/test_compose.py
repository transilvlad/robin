import base64
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import unittest

from docker_fixture import DockerFixture, SUITE, run


def bash():
    if os.name == "nt":
        shell = shutil.which("sh")
        if not shell:
            raise RuntimeError("Git Bash is required for suite initialization tests")
        return str(Path(shell).with_name("bash.exe"))
    return "bash"


def production_model(fixture, backend="dovecot", production=True, overrides=None, postgres_tls=False,
                     postgres_replica=False, overlays=(), profiles=(), override_file=True):
    suite = fixture.root / ".suite"
    suite.mkdir()
    for path in SUITE.glob("docker-compose*.yaml"):
        shutil.copyfile(path, suite / path.name)
    (suite / "mailbox").mkdir()
    for path in (SUITE / "mailbox").glob("*.yaml"):
        shutil.copyfile(path, suite / "mailbox" / path.name)
    shutil.copyfile(SUITE / "init-secrets.sh", suite / "init-secrets.sh")
    run(bash(), str(suite / "init-secrets.sh"))
    # Model merging must not fetch Admin or resolve a developer's real .env.
    admin = fixture.root / "admin.json"
    services = {name: {"image": "admin:fixture"} for name in
                ("suite-admin", "suite-admin-agent", "suite-admin-gateway")}
    # Robin Admin's own Compose file publishes its gateway on every interface.
    services["suite-admin-gateway"]["ports"] = ["3443:3443"]
    admin.write_text(json.dumps({"services": services}), encoding="utf-8")
    admin_overlay = fixture.root / "admin-suite.json"
    # Robin Admin's suite file declares this network, which Compose 2 lets the suite repeat only word for word.
    admin_overlay.write_text(json.dumps({"services": {}, "networks": {"suite": {"external": True, "name": "suite"}}}),
                             encoding="utf-8")
    values = {
        "ROBIN_ADMIN_COMPOSE_FILE": str(admin),
        "ROBIN_ADMIN_SUITE_COMPOSE_FILE": str(admin_overlay),
        "ROBIN_ADMIN_VERSION": "1.9.1", "ROBIN_ADMIN_PUBLIC_URL": "https://localhost:3443",
        "MODULE_PROXY_SECRETS_JSON": json.dumps({"robin-tools": fixture.password}),
        "SESSION_SECRET": fixture.password, "ROBIN_ADMIN_ENCRYPTION_KEY": fixture.password,
        "DB_PASSWORD": fixture.password, "MONITOR_DB_PASSWORD": fixture.password,
        "SUITE_AGENT_CREDENTIAL": fixture.password, "ROBIN_API_AUTH": "fixture:" + fixture.password,
        "SUITE_LOG_MOUNT": str(fixture.root / "logs"),
        "REDIS_ADMIN_DSN": "redis://:" + (suite / "secrets" / "redis_password").read_text().strip()
                           + "@redis-backend:6379",
        "MAIL_HOSTNAME": "mail.example.test", "POSTMASTER_ADDRESS": "postmaster@example.test",
        "MAIL_TLS_DIR": str(fixture.root / "tls"),
        "MAILBOX_BACKEND": backend,
        "ROBIN_IMAGE": "robin-suite:fixture", "CYRUS_IMAGE": "cyrus:fixture",
        "NGINX_IMAGE": "nginx:fixture",
        **{name + "_IMAGE": image for name, image in (
            ("POSTGRES", "postgres:18-alpine"), ("DOVECOT", "dovecot/dovecot:latest"),
            ("REDIS", os.environ.get("ROBIN_TEST_REDIS_IMAGE", "redis:alpine")),
            ("CLAMAV", os.environ.get("ROBIN_TEST_CLAMAV_IMAGE", "clamav/clamav:latest")),
            ("RSPAMD", os.environ.get("ROBIN_TEST_RSPAMD_IMAGE", "rspamd/rspamd:latest")),
            ("ROUNDCUBE", "roundcube/roundcubemail:latest"))},
    }
    values.update(overrides or {})
    return compose_model(suite, values, production, postgres_tls, postgres_replica, overlays, profiles,
                         override_file)


def compose_model(suite, values, production=True, postgres_tls=False, postgres_replica=False, overlays=(),
                  profiles=(), override_file=True):
    (suite / ".env").write_text(
        "\n".join(f"{key}={value}" for key, value in values.items()) + "\n", encoding="utf-8")
    command = ["docker", "compose", "--project-directory", str(suite),
               "--env-file", str(suite / ".env"),
               "-f", str(suite / "docker-compose.yaml")]
    if override_file:
        command.extend(["-f", str(suite / "docker-compose.override.yaml")])
    if production:
        command.extend(["-f", str(suite / "docker-compose.production.yaml")])
    if postgres_tls:
        command.extend(["-f", str(suite / "docker-compose.postgres-tls.yaml")])
    if postgres_replica:
        command.extend(["-f", str(suite / "docker-compose.postgres-replica.yaml")])
    for overlay in overlays:
        command.extend(["-f", str(suite / overlay)])
    for profile in profiles:
        command.extend(["--profile", profile])
    environment = {**os.environ, **values}
    for name in ("MAIL_BIND", "COMPOSE_FILE", "COMPOSE_PROFILES", "COMPOSE_ENV_FILES"):
        environment.pop(name, None)
    return json.loads(run(*command, "config", "--no-env-resolution", "--format", "json",
                          env=environment))


@unittest.skipUnless(os.environ.get("ROBIN_SUITE_DOCKER_TEST") == "1",
                     "Opt in to isolated Compose model acceptance")
class ComposeModelTest(unittest.TestCase):
    def test_postgres_tls_overlay_supports_demo_and_production_with_both_backends(self):
        for production in (False, True):
            for backend in ("dovecot", "cyrus"):
                with self.subTest(production=production, backend=backend), DockerFixture() as fixture:
                    model = production_model(fixture, backend, production, {
                        "POSTGRES_TLS_CERT_FILE": str(fixture.root / "server.crt"),
                        "POSTGRES_TLS_KEY_FILE": str(fixture.root / "server.key"),
                    }, postgres_tls=True)
                    service = model["services"]["suite-postgres"]
                    self.assertEqual(["sh", "/etc/postgresql/suite-start.sh"], service["entrypoint"])
                    self.assertEqual("true", service["environment"]["POSTGRES_TLS_REQUIRED"])
                    self.assertTrue(any(mount["target"] == "/etc/postgresql/suite-start.sh"
                                        and mount["read_only"] for mount in service["volumes"]))
                    self.assertIn("/etc/postgresql/tls:rw,noexec,nosuid,nodev,size=1m,mode=0700",
                                  service["tmpfs"])
                    self.assertTrue({"postgres_tls_cert", "postgres_tls_key"}.issubset(
                        {secret["source"] for secret in service["secrets"]}))
                    self.assertFalse(service.get("ports"))

    def test_postgres_tls_overlay_requires_both_file_paths(self):
        for name in ("POSTGRES_TLS_CERT_FILE", "POSTGRES_TLS_KEY_FILE"):
            with self.subTest(name=name), DockerFixture() as fixture:
                values = {"POSTGRES_TLS_CERT_FILE": str(fixture.root / "server.crt"),
                          "POSTGRES_TLS_KEY_FILE": str(fixture.root / "server.key"), name: ""}
                with self.assertRaises(subprocess.CalledProcessError) as refused:
                    production_model(fixture, overrides=values, postgres_tls=True)
                self.assertIn(name, refused.exception.stderr)

    def test_demo_postgres_runs_the_major_version_the_replica_overlay_builds_on(self):
        # A later major version keeps its data elsewhere in the volume, and would start empty.
        with DockerFixture() as fixture:
            model = production_model(fixture, production=False, overrides={"POSTGRES_IMAGE": ""})
            self.assertEqual("postgres:18", model["services"]["suite-postgres"]["image"])

    def test_postgres_replica_overlay_supports_demo_and_production_with_both_backends(self):
        for production in (False, True):
            for backend in ("dovecot", "cyrus"):
                with self.subTest(production=production, backend=backend), DockerFixture() as fixture:
                    repository = str(fixture.root / "pgbackrest")
                    model = production_model(fixture, backend, production, {
                        "POSTGRES_BACKUP_DIR": repository}, postgres_replica=True)
                    primary = model["services"]["suite-postgres"]
                    standby = model["services"]["suite-postgres-standby"]
                    self.assertEqual("true", primary["environment"]["POSTGRES_WAL_ARCHIVE"])
                    self.assertEqual(["sh", "/etc/postgresql/suite-start.sh"], primary["entrypoint"])
                    self.assertEqual(["CMD-SHELL", "pg_isready -h 127.0.0.1 -U postgres -d robin"],
                                     standby["healthcheck"]["test"])
                    for service, data, writable in ((primary, "postgres-data", True),
                                                    (standby, "postgres-standby-data", False)):
                        self.assertEqual("robin-suite-postgres:pgbackrest", service["image"])
                        mounts = {mount["target"]: mount for mount in service["volumes"]}
                        self.assertEqual(data, mounts["/var/lib/postgresql"]["source"])
                        self.assertEqual(repository, mounts["/var/lib/pgbackrest"]["source"])
                        self.assertEqual(not writable, mounts["/var/lib/pgbackrest"].get("read_only", False))
                        self.assertTrue(mounts["/etc/postgresql/suite-lib.sh"]["read_only"])
                        # Client authentication is written at every start; no fixed file allows more.
                        self.assertTrue(mounts["/etc/postgresql/suite-hba.sh"]["read_only"])
                        self.assertNotIn("/etc/postgresql/suite-hba.conf", mounts)
                    # The primary keeps the replicator role from its secret, in a job
                    # that Compose's init, not PostgreSQL, adopts, and archives through
                    # the suite's script; a failing repository never fills its volume.
                    self.assertTrue(primary["init"])
                    # The standby's script waits for the primary and copies it before it starts
                    # PostgreSQL, and only an init process passes a stop on to it meanwhile.
                    self.assertTrue(standby["init"])
                    mounts = {mount["target"]: mount for mount in primary["volumes"]}
                    for script in ("replication-role", "pgbackrest-archive-push", "pgbackrest-archive-s3"):
                        self.assertTrue(mounts[f"/etc/postgresql/suite-{script}.sh"]["read_only"])
                    self.assertEqual("4GB", primary["environment"]["PGBACKREST_ARCHIVE_PUSH_QUEUE_MAX"])
                    self.assertEqual("60", primary["environment"]["POSTGRES_ARCHIVE_TIMEOUT"])
                    self.assertEqual("8GB", primary["environment"]["POSTGRES_MAX_SLOT_WAL_KEEP_SIZE"])
                    self.assertIn("postgres_replication_password", {secret["source"] for secret in primary["secrets"]})
                    # Only the primary answers as postgres-backend, which every client uses.
                    self.assertIn("postgres-backend", primary["networks"]["suite"]["aliases"])
                    self.assertEqual(["postgres-standby"], standby["networks"]["suite"]["aliases"])
                    # The standby logs in as replicator only, never as the superuser.
                    self.assertEqual({"postgres_replication_password"},
                                     {secret["source"] for secret in standby["secrets"]})
                    self.assertFalse(standby.get("ports"))
                    self.assertFalse(primary.get("ports"))

    def test_postgres_replica_failover_swaps_only_the_data_volumes(self):
        with DockerFixture() as fixture:
            model = production_model(fixture, overrides={
                "POSTGRES_BACKUP_DIR": str(fixture.root / "pgbackrest"),
                "POSTGRES_DATA_VOLUME": "postgres-standby-data",
                "POSTGRES_STANDBY_VOLUME": "postgres-data"}, postgres_replica=True)
            services = model["services"]
            for name, data in (("suite-postgres", "postgres-standby-data"),
                               ("suite-postgres-standby", "postgres-data")):
                mounts = {mount["target"]: mount["source"] for mount in services[name]["volumes"]}
                self.assertEqual(data, mounts["/var/lib/postgresql"])
            self.assertIn("postgres-backend", services["suite-postgres"]["networks"]["suite"]["aliases"])
            self.assertEqual({"suite-postgres-data", "suite-postgres-standby-data"},
                             {model["volumes"][key]["name"] for key in ("postgres-data", "postgres-standby-data")})

    def test_postgres_replica_overlay_requires_a_backup_directory(self):
        with DockerFixture() as fixture:
            with self.assertRaises(subprocess.CalledProcessError) as refused:
                production_model(fixture, overrides={"POSTGRES_BACKUP_DIR": ""}, postgres_replica=True)
            self.assertIn("POSTGRES_BACKUP_DIR", refused.exception.stderr)

    def s3_values(self, fixture):
        return {"POSTGRES_BACKUP_DIR": str(fixture.root / "pgbackrest"), "POSTGRES_S3_BUCKET": "robin-backups",
                "POSTGRES_S3_ENDPOINT": "minio.internal.example", "POSTGRES_S3_REGION": "us-east-1",
                "POSTGRES_BACKUP_S3_FILE": str(fixture.root / "pgbackrest-s3.conf")}

    def test_postgres_s3_overlay_gives_both_servers_the_encrypted_repository(self):
        for production in (False, True):
            with self.subTest(production=production), DockerFixture() as fixture:
                model = production_model(fixture, production=production, overrides=self.s3_values(fixture),
                                         postgres_replica=True, overlays=("docker-compose.postgres-s3.yaml",))
                for name in ("suite-postgres", "suite-postgres-standby"):
                    service = model["services"][name]
                    environment = service["environment"]
                    self.assertEqual("s3", environment["PGBACKREST_REPO2_TYPE"])
                    self.assertEqual("robin-backups", environment["PGBACKREST_REPO2_S3_BUCKET"])
                    self.assertEqual("aes-256-cbc", environment["PGBACKREST_REPO2_CIPHER_TYPE"])
                    self.assertEqual("4GB", environment["POSTGRES_S3_QUEUE_MAX"])
                    # Self-hosted storage needs no host names per bucket.
                    self.assertEqual("path", environment["PGBACKREST_REPO2_S3_URI_STYLE"])
                    self.assertEqual("443", environment["PGBACKREST_REPO2_STORAGE_PORT"])
                    # The entrypoint names the CA only when its secret has one.
                    self.assertNotIn("PGBACKREST_REPO2_STORAGE_CA_FILE", environment)
                    self.assertTrue({"postgres_backup_s3", "postgres_backup_s3_ca"}.issubset(
                        {secret["source"] for secret in service["secrets"]}))
                    self.assertIn("/etc/pgbackrest/conf.d:rw,noexec,nosuid,nodev,size=1m,mode=0700",
                                  service["tmpfs"])
                # S3 never holds back this host's standby, which reads the local repository.
                self.assertEqual("1", model["services"]["suite-postgres-standby"]["environment"]["PGBACKREST_REPO"])
                self.assertNotIn("PGBACKREST_REPO", model["services"]["suite-postgres"]["environment"])
                # The keys reach the containers only as a secret.
                self.assertFalse(any("KEY" in name for name in model["services"]["suite-postgres"]["environment"]))
                # Without POSTGRES_S3_CA_FILE, init-secrets.sh's empty CA trusts the image's CAs.
                ca = Path(model["secrets"]["postgres_backup_s3_ca"]["file"])
                self.assertEqual(fixture.root / ".suite" / "secrets" / "postgres_backup_s3_ca", ca)
                self.assertEqual(0, ca.stat().st_size)

    def test_postgres_s3_overlay_takes_a_private_ca(self):
        with DockerFixture() as fixture:
            model = production_model(fixture, overrides={
                **self.s3_values(fixture), "POSTGRES_S3_CA_FILE": str(fixture.root / "s3-ca.crt")},
                postgres_replica=True, overlays=("docker-compose.postgres-s3.yaml",))
            self.assertEqual(str(fixture.root / "s3-ca.crt"), model["secrets"]["postgres_backup_s3_ca"]["file"])

    def test_postgres_s3_overlay_requires_its_storage_and_keys(self):
        for name in ("POSTGRES_S3_BUCKET", "POSTGRES_S3_ENDPOINT", "POSTGRES_S3_REGION", "POSTGRES_BACKUP_S3_FILE"):
            with self.subTest(name=name), DockerFixture() as fixture:
                with self.assertRaises(subprocess.CalledProcessError) as refused:
                    production_model(fixture, overrides={**self.s3_values(fixture), name: ""}, postgres_replica=True,
                                     overlays=("docker-compose.postgres-s3.yaml",))
                self.assertIn(name, refused.exception.stderr)

    def remote_standby_model(self, fixture, profiles=()):
        return production_model(fixture, overrides={
            **self.s3_values(fixture), "POSTGRES_PUBLISH_ADDRESS": "10.0.0.5",
            "POSTGRES_PRIMARY_HOST": "db1.example.test", "POSTGRES_PRIMARY_CA_FILE": str(fixture.root / "ca.crt"),
            "POSTGRES_TLS_CERT_FILE": str(fixture.root / "server.crt"),
            "POSTGRES_TLS_KEY_FILE": str(fixture.root / "server.key"),
        }, postgres_tls=True, postgres_replica=True, profiles=profiles, overlays=(
            "docker-compose.postgres-s3.yaml", "docker-compose.postgres-remote-standby.yaml"))

    def test_postgres_remote_standby_streams_over_verified_tls_from_another_host(self):
        # The primary's host starts the suite as usual, and no standby with it.
        with DockerFixture() as fixture:
            self.assertNotIn("suite-postgres-standby", self.remote_standby_model(fixture)["services"])
        with DockerFixture() as fixture:
            model = self.remote_standby_model(fixture, profiles=("remote-standby",))
            primary = model["services"]["suite-postgres"]
            standby = model["services"]["suite-postgres-standby"]
            self.assertEqual([("10.0.0.5", "5432", 5432)],
                             [(port["host_ip"], port["published"], port["target"]) for port in primary["ports"]])
            # A published primary refuses to start without its certificate.
            self.assertEqual("true", primary["environment"]["POSTGRES_TLS_REQUIRED"])
            self.assertEqual({"postgres_replication_password", "postgres_backup_s3", "postgres_backup_s3_ca",
                              "postgres_primary_ca"}, {secret["source"] for secret in standby["secrets"]})
            # The standby's host runs no primary, so nothing waits for one there.
            self.assertFalse(standby.get("depends_on"))
            self.assertEqual("db1.example.test", standby["environment"]["POSTGRES_PRIMARY_HOST"])
            self.assertEqual("verify-full", standby["environment"]["PGSSLMODE"])
            # Which the health check does not take: it asks the standby, which serves no TLS.
            self.assertEqual(["CMD-SHELL", "PGSSLMODE=disable pg_isready -h 127.0.0.1 -U postgres -d robin"],
                             standby["healthcheck"]["test"])
            self.assertEqual("2", standby["environment"]["PGBACKREST_REPO"])
            self.assertIn("postgres_primary_ca", {secret["source"] for secret in standby["secrets"]})

    def test_production_mounts_files_only_over_files_present_in_read_only_directories(self):
        # Docker cannot create a mount point inside a read-only bind mount, so a
        # file mounted into one needs a file of the same name already there.
        for backend in ("dovecot", "cyrus"):
            with self.subTest(backend=backend), DockerFixture() as fixture:
                model = production_model(fixture, backend)
                suite = fixture.root / ".suite"
                for name, service in model["services"].items():
                    binds = [mount for mount in service.get("volumes", []) if mount["type"] == "bind"]
                    for directory in binds:
                        if not directory.get("read_only"):
                            continue
                        source = Path(directory["source"])
                        if source.is_relative_to(suite):
                            source = SUITE / source.relative_to(suite)
                        if not source.is_dir():
                            continue
                        for mount in binds:
                            if mount["target"].startswith(directory["target"].rstrip("/") + "/"):
                                inside = mount["target"][len(directory["target"].rstrip("/")) + 1:]
                                self.assertTrue((source / inside).exists(),
                                                f"{name}: {mount['target']} has no file to mount over in {source}")

    def test_ansible_template_supplies_production_authentication_for_both_backends(self):
        import yaml
        from jinja2 import Environment, StrictUndefined

        examples = SUITE.parent / "examples" / "ansible"
        template_environment = Environment(undefined=StrictUndefined)
        template_environment.filters["b64decode"] = lambda value: base64.b64decode(value).decode()
        template = template_environment.from_string(
            (examples / "templates" / "env.j2").read_text(encoding="utf-8"))
        tasks = [task["ansible.builtin.command"] for play in yaml.safe_load((examples / "site.yml").read_text())
                 for task in play["tasks"] if "ansible.builtin.command" in task]
        compose_tasks = [task for task in tasks if task["argv"][:2] == ["docker", "compose"]
                         and "version" not in task["argv"]]
        self.assertEqual(3, len(compose_tasks))
        for backend in ("dovecot", "cyrus"):
            with self.subTest(backend=backend), DockerFixture() as fixture:
                production_model(fixture, backend)
                suite = fixture.root / ".suite"
                variables = yaml.safe_load(
                    (examples / "group_vars" / "robin_suite.example.yml").read_text())
                variables.update(yaml.safe_load(
                    (examples / "group_vars" / "robin_suite.vault.example.yml").read_text()))
                variables["robin_suite_secrets"] = {
                    name: secrets.token_hex(32) for name in variables["robin_suite_secrets"]}
                redis_password = (suite / "secrets" / "redis_password").read_bytes()
                variables.update({
                    "robin_suite_revision": "a" * 40,
                    "robin_suite_mailbox_backend": backend,
                    "robin_suite_install_dir": str(fixture.root),
                    "robin_suite_tls_dir": str(fixture.root / "tls"),
                    "suite_redis_password": {"content": base64.b64encode(redis_password).decode()},
                })
                variables["robin_suite_images"] = {
                    name: "fixture@sha256:" + "a" * 64
                    for name in variables["robin_suite_images"]}
                values = dict(line.split("=", 1) for line in template.render(**variables).splitlines()
                              if line and not line.startswith("#"))
                values.update({
                    "ROBIN_ADMIN_COMPOSE_FILE": str(fixture.root / "admin.json"),
                    "ROBIN_ADMIN_SUITE_COMPOSE_FILE": str(fixture.root / "admin-suite.json"),
                })
                services = compose_model(suite, values)["services"]
                # COMPOSE_FILE in .env names files relative to the folder a command runs in.
                for task in compose_tasks:
                    folder = template_environment.from_string(task.get("chdir", "/")).render(**variables)
                    environment = {name: value for name, value in os.environ.items()
                                   if not name.startswith("COMPOSE_")}
                    options = task["argv"][:next(position for position, word in enumerate(task["argv"])
                                                 if word in ("config", "up", "ps"))]
                    files = run(*(template_environment.from_string(word).render(**variables) for word in options),
                                "config", "--no-env-resolution", "--format", "json", cwd=folder, env=environment)
                    self.assertEqual(services["suite-robin"]["image"],
                                     json.loads(files)["services"]["suite-robin"]["image"])
                expected = "suite-admin:" + variables["robin_suite_secrets"]["api"]
                self.assertEqual(expected, services["suite-robin"]["environment"]["ROBIN_API_AUTH"])
                self.assertEqual(expected, services["suite-admin"]["environment"]["ROBIN_API_AUTH"])
                self.assertEqual(
                    f"redis://:{redis_password.decode().strip()}@redis-backend:6379",
                    services["suite-admin"]["environment"]["REDIS_ADMIN_DSN"])
                if backend == "cyrus":
                    self.assertEqual(expected, services["suite-cyrus"]["environment"]["ROBIN_API_AUTH"])

    def test_production_mailbox_models_use_tls_auth_and_shared_scanner_secrets(self):
        for backend in ("dovecot", "cyrus"):
            with self.subTest(backend=backend), DockerFixture() as fixture:
                model = production_model(fixture, backend)
                services = model["services"]
                robin = services["suite-robin"]
                self.assertEqual("fixture:" + fixture.password, robin["environment"]["ROBIN_API_AUTH"])
                self.assertEqual(robin["environment"]["ROBIN_API_AUTH"],
                                 services["suite-admin"]["environment"]["ROBIN_API_AUTH"])
                password = (fixture.root / ".suite" / "secrets" / "redis_password").read_text().strip()
                self.assertEqual(f"redis://:{password}@redis-backend:6379",
                                 services["suite-admin"]["environment"]["REDIS_ADMIN_DSN"])
                self.assertFalse(any("demo-tls" in mount.get("source", "") for mount in robin["volumes"]))
                mailbox = services["suite-dovecot" if backend == "dovecot" else "suite-imap-proxy"]
                if backend == "dovecot":
                    self.assertEqual("postmaster@example.test", mailbox["environment"]["POSTMASTER_ADDRESS"])
                    self.assertTrue(any(mount["target"] == "/etc/dovecot/conf.d/10-ssl-certificates.conf"
                                        and mount["source"].endswith("production-tls.conf")
                                        and mount["read_only"] for mount in mailbox["volumes"]))
                if backend == "cyrus":
                    for name in ("suite-cyrus", "suite-imap-proxy"):
                        self.assertEqual(robin["environment"]["ROBIN_API_AUTH"],
                                         services[name]["environment"]["ROBIN_API_AUTH"])
                self.assertTrue(any("mail-tls" in mount["target"] or "/nginx/certs/" in mount["target"]
                                    for mount in mailbox["volumes"]))
                self.assertTrue(any(mount["target"] == "/templates/rspamd.json5"
                                    and "cfg-production" in mount["source"]
                                    for mount in services["suite-config-init"]["volumes"]))
                self.assertTrue(any(mount["target"] == "/templates/queue.json5"
                                    and "cfg-production" in mount["source"]
                                    for mount in services["suite-config-init"]["volumes"]))
                self.assertEqual(["sh", "/etc/redis/suite-start.sh"], services["suite-redis"]["command"])
                self.assertTrue(any(mount["target"] == "/etc/redis/suite-production.conf"
                                    and mount["read_only"]
                                    for mount in services["suite-redis"]["volumes"]))
                for name in ("suite-robin", "suite-postgres", "suite-redis", "suite-clamav",
                             "suite-rspamd", "suite-roundcube",
                             *(("suite-dovecot",) if backend == "dovecot" else ("suite-cyrus", "suite-imap-proxy"))):
                    service = services[name]
                    self.assertGreater(int(service["mem_limit"]), 0, name)
                    self.assertEqual(service["mem_limit"], service["memswap_limit"], name)
                    self.assertGreater(float(service["cpus"]), 0, name)
                    self.assertGreater(service["pids_limit"], 0, name)
                    self.assertIn("stop_grace_period", service, name)
                self.assertGreaterEqual(int(services["suite-clamav"]["mem_limit"]), 4 * 1024 ** 3)
                if backend == "cyrus":
                    self.assertEqual("production", mailbox["environment"]["MAIL_TLS_PROFILE"])
                    tls = [mount for mount in mailbox["volumes"] if mount["target"].startswith("/run/mail-tls")]
                    self.assertEqual(1, len(tls))
                    self.assertEqual("/run/mail-tls", tls[0]["target"])
                    self.assertTrue(tls[0]["read_only"])
                    self.assertFalse(any("dovecot/certs" in mount["source"].replace("\\", "/")
                                         for mount in mailbox["volumes"]))
                for service in (robin, mailbox):
                    self.assertTrue(all(item.get("host_ip") == "127.0.0.1" for item in service["ports"]))
                self.assertTrue(any(mount["target"].endswith("03-mail-domains-and-sender-grants.sql")
                                    for mount in services["suite-postgres"]["volumes"]))
                self.assertEqual({"redis_auth", "redis_acl", "redis_password"},
                                 {secret["source"] for secret in services["suite-redis"]["secrets"]})
                self.assertEqual({"rspamd_controller", "rspamd_redis"},
                                 {secret["source"] for secret in services["suite-rspamd"]["secrets"]})
                self.assertFalse(services["suite-redis"].get("ports"))

    def test_scanner_replicas_run_like_their_first_scanner_with_their_own_state(self):
        for production in (False, True):
            with self.subTest(production=production), DockerFixture() as fixture:
                services = production_model(fixture, production=production,
                                            profiles=("scanner-replicas",))["services"]
                for first, replica, alias, own in (
                        ("suite-rspamd", "suite-rspamd-2", "spam-backend", {"/var/lib/rspamd", "/var/log"}),
                        ("suite-clamav", "suite-clamav-2", "antivirus-backend", {"/var/log/clamav"})):
                    source, copy_ = services[first], services[replica]
                    for key in ("image", "platform", "entrypoint", "mem_limit", "memswap_limit", "cpus",
                                "pids_limit", "healthcheck", "secrets", "restart", "security_opt",
                                "stop_grace_period", "logging"):
                        self.assertEqual(source.get(key), copy_.get(key), f"{replica} {key}")
                    self.assertEqual(replica, copy_["container_name"])
                    self.assertIn(alias, copy_["networks"]["suite-scan"]["aliases"])
                    self.assertNotIn("suite", copy_["networks"])
                    mounts = {mount["target"]: mount for mount in source["volumes"]}
                    copies = {mount["target"]: mount for mount in copy_["volumes"]}
                    self.assertEqual(set(mounts), set(copies))
                    for target in mounts:
                        same = mounts[target]["source"] == copies[target]["source"]
                        self.assertEqual(target not in own, same, f"{replica} {target}")
                # The replica shares the signatures and runs clamd alone, never downloading them.
                self.assertEqual(services["suite-clamav"].get("environment"),
                                 services["suite-clamav-2"].get("environment"))
                self.assertEqual(["sh", "/etc/clamav/suite-start.sh"], services["suite-clamav"]["entrypoint"])
                self.assertIsNone(services["suite-clamav"].get("command"))
                self.assertEqual(["--foreground"], services["suite-clamav-2"]["command"])
                self.assertEqual({"suite-clamav": "service_healthy"},
                                 {name: value["condition"]
                                  for name, value in services["suite-clamav-2"]["depends_on"].items()})

    def test_scanner_replicas_start_only_with_their_profile(self):
        for production in (False, True):
            with self.subTest(production=production), DockerFixture() as fixture:
                services = production_model(fixture, production=production)["services"]
                self.assertTrue({"suite-rspamd", "suite-clamav"} <= set(services))
                self.assertFalse({"suite-rspamd-2", "suite-clamav-2"} & set(services))

    def test_robin_reads_the_robin_admin_dkim_api_key_its_configuration_names(self):
        for production in (False, True):
            with self.subTest(production=production), DockerFixture() as fixture:
                model = production_model(fixture, production=production)
                secrets = {secret["source"]: secret.get("target", secret["source"])
                           for secret in model["services"]["suite-robin"]["secrets"]}
                target = secrets["robin_admin_dkim_api_key"]
                if not target.startswith("/"):
                    target = "/run/secrets/" + target
                self.assertTrue(Path(model["secrets"]["robin_admin_dkim_api_key"]["file"]).samefile(
                    fixture.root / ".suite" / "secrets" / "robin_admin_dkim_api_key"))
                config = (SUITE / ("cfg-production" if production else "cfg") / "rspamd.json5").read_text()
                self.assertIn(f'apiKeyFile: "{target}"', config)

    def test_robin_and_robin_admin_share_the_key_the_bots_post_reports_with(self):
        for production in (False, True):
            with self.subTest(production=production), DockerFixture() as fixture:
                model = production_model(fixture, production=production)
                key = fixture.root / ".suite" / "secrets" / "robin_admin_ingest_api_key"
                self.assertRegex(key.read_text(encoding="utf-8"), r"\A[0-9a-f]{64}\n\Z")
                self.assertTrue(Path(model["secrets"]["robin_admin_ingest_api_key"]["file"]).samefile(key))
                robin, admin = model["services"]["suite-robin"], model["services"]["suite-admin"]
                for service in (robin, admin):
                    self.assertIn("robin_admin_ingest_api_key", [secret["source"] for secret in service["secrets"]])
                # The name the bots' secret reference resolves through, and the one Robin Admin provisions from.
                self.assertEqual("/run/secrets/robin_admin_ingest_api_key",
                                 robin["environment"]["ROBIN_ADMIN_INGEST_API_KEY_FILE"])
                self.assertEqual("/run/secrets/robin_admin_ingest_api_key",
                                 admin["environment"]["ROBIN_INGEST_API_KEY_FILE"])

    def test_robin_admin_registers_rspamd_with_its_folders_and_the_controller_passwords(self):
        for production in (False, True):
            with self.subTest(production=production), DockerFixture() as fixture:
                model = production_model(fixture, production=production)
                admin = model["services"]["suite-admin"]
                rspamd = next(entry for entry in json.loads(admin["environment"]["FLEET_SERVICES_BOOTSTRAP_JSON"])
                              if entry["serviceId"] == "rspamd")
                self.assertEqual("rspamd", rspamd["serviceType"])
                # The controller's alias on the network Robin Admin shares with it.
                self.assertEqual("http://spam-backend:11334", rspamd["controllerUrl"])
                self.assertIn("suite-scan", admin["networks"])
                # Inside the volume Robin Admin keeps its Rspamd workspace in.
                store = next(volume["target"] for volume in admin["volumes"] if volume["source"] == "rspamd-store")
                self.assertEqual(store, rspamd["storeDir"])
                self.assertTrue(rspamd["trainingDir"].startswith(store + "/"))
                # Where Compose mounts each of the service's secrets.
                mounted = {}
                for secret in admin["secrets"]:
                    target = secret.get("target", secret["source"])
                    mounted[target if target.startswith("/") else "/run/secrets/" + target] = secret["source"]
                for name in ("controller", "enable"):
                    self.assertEqual(f"rspamd_{name}_password", mounted.get(rspamd[name + "PasswordFile"]))
                # The same passwords Rspamd's controller takes, in both profiles.
                self.assertIn("/etc/rspamd/override.d/worker-controller.inc",
                              {secret.get("target") for secret in model["services"]["suite-rspamd"]["secrets"]
                               if secret["source"] == "rspamd_controller"})
                # No other service is handed the passwords themselves.
                for name, service in model["services"].items():
                    if name != "suite-admin":
                        self.assertFalse({"rspamd_controller_password", "rspamd_enable_password"}
                                         & {secret["source"] for secret in service.get("secrets", [])}, name)

    def test_s3_overlay_runs_a_store_only_robin_reaches_and_gives_robin_its_key(self):
        for production in (False, True):
            with self.subTest(production=production), DockerFixture() as fixture:
                model = production_model(fixture, production=production, overlays=("docker-compose.s3.yaml",))
                store = model["services"]["suite-garage"]
                # Nothing but Robin is on the store's network, which leads nowhere else.
                self.assertEqual(["suite-s3"], list(store["networks"]))
                self.assertEqual(["object-store"], store["networks"]["suite-s3"]["aliases"])
                self.assertTrue(model["networks"]["suite-s3"]["internal"])
                self.assertEqual({"suite-garage", "suite-robin"}, {
                    name for name, service in model["services"].items() if "suite-s3" in service.get("networks", {})})
                self.assertNotIn("ports", store)
                self.assertTrue(store["read_only"])
                # The only places it writes besides its data: its configuration and SQLite's temporary files.
                self.assertEqual({"/run/garage", "/tmp"}, {mount.split(":")[0] for mount in store["tmpfs"]})
                self.assertEqual(["ALL"], store["cap_drop"])
                self.assertIn("no-new-privileges:true", store["security_opt"])
                self.assertEqual("robin-mail", store["environment"]["S3_BUCKET"])
                self.assertEqual("dxflrs/garage:v2.6.0", store["build"]["args"]["GARAGE_IMAGE"])
                self.assertEqual({"garage_rpc_secret", "s3_access_key", "s3_secret_key"},
                                 {secret["source"] for secret in store["secrets"]})
                # One place for the objects and their index, which are useless apart.
                self.assertEqual({"suite-garage-data": "/var/lib/garage"},
                                 {model["volumes"][volume["source"]]["name"]: volume["target"]
                                  for volume in store["volumes"]})
                # What production preflight requires of every service, and a bounded log.
                self.assertTrue(all(store.get(limit) for limit in ("mem_limit", "cpus", "pids_limit")))
                self.assertEqual({"max-size": "10m", "max-file": "3"}, store["logging"]["options"])

                robin = model["services"]["suite-robin"]
                self.assertEqual("/run/secrets/s3_access_key", robin["environment"]["S3_ACCESS_KEY_FILE"])
                self.assertEqual("/run/secrets/s3_secret_key", robin["environment"]["S3_SECRET_KEY_FILE"])
                self.assertTrue({"s3_access_key", "s3_secret_key", "mta_db_password"}.issubset(
                    {secret["source"] for secret in robin["secrets"]}))
                # The store's own secret stays with the store, and no key is in the environment.
                self.assertNotIn("garage_rpc_secret", {secret["source"] for secret in robin["secrets"]})
                self.assertFalse(any(name.endswith("_KEY") for name in robin["environment"]))
                # Mail flows while the store is down, so Robin does not wait for it to be healthy.
                self.assertEqual("service_started", robin["depends_on"]["suite-garage"]["condition"])
                # What Robin had before the overlay is kept.
                self.assertEqual("/run/secrets/mta_db_password", robin["environment"]["MTA_DB_PASSWORD_FILE"])
                self.assertTrue({"suite", "suite-scan"}.issubset(robin["networks"]))

                secrets = fixture.root / ".suite" / "secrets"
                self.assertRegex((secrets / "s3_access_key").read_text(), r"\AGK[0-9a-f]{24}\n\Z")
                for name in ("s3_secret_key", "garage_rpc_secret"):
                    self.assertRegex((secrets / name).read_text(), r"\A[0-9a-f]{64}\n\Z")

    def test_s3_overlay_keeps_the_objects_where_s3_data_dir_says(self):
        with DockerFixture() as fixture:
            model = production_model(fixture, overrides={"S3_DATA_DIR": str(fixture.root / "objects"),
                                                         "S3_BUCKET": "copies"},
                                     overlays=("docker-compose.s3.yaml",))
            store = model["services"]["suite-garage"]
            data = next(volume for volume in store["volumes"] if volume["target"] == "/var/lib/garage")
            self.assertEqual("bind", data["type"])
            self.assertEqual(fixture.root / "objects", Path(data["source"]))
            self.assertEqual("copies", store["environment"]["S3_BUCKET"])

    def test_without_the_s3_overlay_the_suite_has_no_store_and_s3_storage_is_off(self):
        with DockerFixture() as fixture:
            model = production_model(fixture)
            self.assertNotIn("suite-garage", model["services"])
            self.assertNotIn("suite-s3", model["networks"])
            self.assertFalse(any(name.startswith("S3_") for name in model["services"]["suite-robin"]["environment"]))
        for folder in ("cfg",):
            config = (SUITE / folder / "s3.json5").read_text()
            self.assertIn("enabled: false", config)
            # Nothing to resolve while the overlay is absent: a missing secret stops Robin.
            self.assertNotRegex(config, r'(?m)^\s*\w+:\s*"\{\$secret:')
            self.assertIn('endpoint: "http://object-store:3900"', config)

    def test_postgres_is_healthy_only_once_its_server_takes_tcp_connections(self):
        # The image's first start initialises the database with a server on its socket alone.
        for production in (False, True):
            with self.subTest(production=production), DockerFixture() as fixture:
                service = production_model(fixture, production=production)["services"]["suite-postgres"]
                self.assertEqual(["CMD-SHELL", "pg_isready -h 127.0.0.1 -U postgres -d robin"],
                                 service["healthcheck"]["test"])

    def test_demo_defaults_to_loopback_without_production_secret_mounts(self):
        with DockerFixture() as fixture:
            services = production_model(fixture, production=False)["services"]
            self.assertFalse(services["suite-redis"].get("secrets"))
            # The demo Rspamd takes its controller passwords, which Robin Admin is given too,
            # and not the Redis credential of production.
            self.assertEqual(["rspamd_controller"],
                             [secret["source"] for secret in services["suite-rspamd"]["secrets"]])
            for name in ("suite-robin", "suite-dovecot"):
                self.assertTrue(all(port["host_ip"] == "127.0.0.1" for port in services[name]["ports"]))

    def test_production_refuses_missing_api_credential_or_required_deployment_inputs(self):
        for name in ("ROBIN_API_AUTH", "REDIS_ADMIN_DSN", "MAIL_TLS_DIR", "RSPAMD_IMAGE", "POSTMASTER_ADDRESS"):
            with self.subTest(name=name), DockerFixture() as fixture:
                with self.assertRaises(subprocess.CalledProcessError) as refused:
                    production_model(fixture, overrides={name: ""})
                self.assertIn(name, refused.exception.stderr)


@unittest.skipUnless(os.environ.get("ROBIN_SUITE_DOCKER_TEST") == "1",
                     "Opt in to isolated Compose model acceptance")
class ProductionHardeningModelTest(unittest.TestCase):
    """Availability and isolation properties of the rendered production model."""

    @classmethod
    def setUpClass(cls):
        cls.models = {}
        for backend in ("dovecot", "cyrus"):
            with DockerFixture() as fixture:
                cls.models[backend] = production_model(fixture, backend)

    def each_backend(self):
        for backend, model in self.models.items():
            with self.subTest(backend=backend):
                yield backend, model["services"]

    def test_rspamd_health_probes_the_scanning_worker_not_only_its_configuration(self):
        for _, services in self.each_backend():
            probe = " ".join(services["suite-rspamd"]["healthcheck"]["test"])
            self.assertNotIn("configtest", probe)
            self.assertIn("127.0.0.1:11333", probe)
            self.assertIn("GET /ping", probe)

    def test_robin_start_does_not_wait_for_clamav_signature_freshness(self):
        for _, services in self.each_backend():
            depends = services["suite-robin"]["depends_on"]
            self.assertEqual("service_started", depends["suite-clamav"]["condition"])
            self.assertEqual("service_healthy", depends["suite-postgres"]["condition"])
            # Signature age stays visible on ClamAV's own health.
            self.assertIn("/usr/local/bin/suite-clamav-healthcheck.sh",
                          services["suite-clamav"]["healthcheck"]["test"])

    def test_unauthenticated_scanners_and_cyrus_delivery_are_off_the_shared_network(self):
        # Rspamd's scanning worker signs DKIM for a supplied User, clamd accepts
        # SHUTDOWN and Cyrus pre-authorizes LMTP: none may share Roundcube's,
        # Admin's or modules' network.
        for backend, services in self.each_backend():
            networks = self.models[backend]["networks"]
            self.assertEqual("suite-scan", networks["suite-scan"]["name"])
            self.assertFalse(networks["suite-scan"].get("internal"), "Rspamd needs DNS; FreshClam updates")
            for name in ("suite-rspamd", "suite-clamav", "suite-redis"):
                self.assertEqual({"suite-scan"}, set(services[name]["networks"]), name)
            self.assertEqual(["spam-backend"], services["suite-rspamd"]["networks"]["suite-scan"]["aliases"])
            self.assertEqual(["antivirus-backend"],
                             services["suite-clamav"]["networks"]["suite-scan"]["aliases"])
            self.assertEqual(["redis-backend"], services["suite-redis"]["networks"]["suite-scan"]["aliases"])
            for name in ("suite-robin", "suite-admin"):
                self.assertIn("suite-scan", services[name]["networks"], name)
            for name in ("suite-roundcube", "suite-admin-gateway", "suite-admin-agent", "suite-postgres"):
                self.assertNotIn("suite-scan", services[name].get("networks", {}), name)
            if backend == "cyrus":
                self.assertEqual("suite-mailbox", networks["suite-mailbox"]["name"])
                cyrus = services["suite-cyrus"]["networks"]
                self.assertEqual({"suite-mailbox"}, set(cyrus))
                self.assertEqual({"lmtp-backend", "mailbox-backend"},
                                 set(cyrus["suite-mailbox"]["aliases"]))
                self.assertEqual({"suite", "suite-mailbox"}, set(services["suite-imap-proxy"]["networks"]))
                self.assertEqual(["mta-backend"], services["suite-robin"]["networks"]["suite-mailbox"]["aliases"])
                for name in ("suite-roundcube", "suite-admin", "suite-postgres"):
                    self.assertNotIn("suite-mailbox", services[name].get("networks", {}), name)

    def test_production_services_cannot_gain_privileges_through_exec(self):
        for backend, services in self.each_backend():
            # The Dovecot compatibility backend is not yet verified with this option.
            mailbox = () if backend == "dovecot" else ("suite-cyrus", "suite-imap-proxy")
            for name in ("suite-robin", "suite-postgres", "suite-redis", "suite-clamav", "suite-rspamd",
                         "suite-roundcube", *mailbox):
                self.assertIn("no-new-privileges:true", services[name].get("security_opt", []), name)

    def test_root_robin_keeps_only_listener_and_secret_reading_capabilities(self):
        for _, services in self.each_backend():
            robin = services["suite-robin"]
            self.assertEqual(["ALL"], robin["cap_drop"])
            self.assertEqual({"NET_BIND_SERVICE", "DAC_OVERRIDE"}, set(robin["cap_add"]))

    def test_robin_can_start_every_listener_worker_within_its_process_limit(self):
        server = (SUITE / "cfg-production" / "server.json5").read_text()
        workers = sum(int(size) for size in re.findall(r"\bmaximumPoolSize:\s*(\d+)", server))
        self.assertGreater(workers, 0)
        for _, services in self.each_backend():
            # The queue, the API, the database and scanner pools and the JVM's own threads need the rest.
            self.assertGreaterEqual(services["suite-robin"]["pids_limit"], workers * 2)

    def test_one_mailbox_user_cannot_take_most_imap_processes(self):
        etc = SUITE / "etc"
        imapd = dict(re.findall(r"^(\w+):\s*(\S+)", (etc / "cyrus" / "imapd.conf").read_text(), re.M))
        per_user = int(imapd.get("maxlogins_per_user", 0))
        self.assertGreater(per_user, 0)
        # The JMAP release reads the same imapd.conf under its own process list.
        children = 0
        for master in ("cyrus.conf", "cyrus-jmap.conf"):
            services = {name: int(value) for name, value in re.findall(
                r"^\s*(\w+)\s+cmd=.*maxchild=(\d+)", (etc / "cyrus" / master).read_text(), re.M)}
            self.assertLessEqual(per_user * 4, services["imap"], master)
            children = max(children, sum(services.values()))
        # Every login arrives from the IMAP proxy's address: a host cap would cap everyone.
        self.assertEqual(0, int(imapd.get("maxlogins_per_host", 0)))
        mail = (etc / "dovecot" / "conf.d" / "10-mail.conf").read_text()
        master = (etc / "dovecot" / "conf.d" / "10-master.conf").read_text()
        userip = int(re.search(r"^mail_max_userip_connections = (\d+)", mail, re.M).group(1))
        imap = int(re.search(r"service imap \{\s*process_limit = (\d+)", master).group(1))
        self.assertLessEqual(userip * 4, imap)
        for backend, services in self.each_backend():
            if backend == "cyrus":
                # Cyrus master, saslauthd, rsyslog and daemons need headroom beyond the children.
                self.assertGreaterEqual(services["suite-cyrus"]["pids_limit"], children + 64)

    def test_production_keeps_admin_on_loopback_without_the_local_override_file(self):
        # Explicit -f lists skip docker-compose.override.yaml; exposure must not depend on it.
        for override_file in (True, False):
            with self.subTest(override_file=override_file), DockerFixture() as fixture:
                services = production_model(fixture, override_file=override_file)["services"]
                ports = services["suite-admin-gateway"]["ports"]
                self.assertEqual([("127.0.0.1", 3443)], [(port.get("host_ip"), port["target"]) for port in ports])

    def test_postgres_reserves_connections_for_robin_and_caps_webmail_and_admin(self):
        limits = (SUITE / "db-init" / "04-connection-limits.sql").read_text(encoding="utf-8")
        caps = {role: int(value) for role, value in
                re.findall(r"ALTER ROLE (\w+) CONNECTION LIMIT (\d+);", limits)}
        self.assertEqual({"robin_roundcube", "robin_admin", "robin_monitor"}, set(caps))
        self.assertIn("GRANT pg_use_reserved_connections TO robin_mta, robin_mailbox", limits)
        # Robin Admin's default pools: API 30, sessions 10, PostgreSQL administration 4, leader lock 1.
        self.assertGreaterEqual(caps["robin_admin"], 45)
        for _, services in self.each_backend():
            service = services["suite-postgres"]
            settings = dict(value.split("=", 1) for flag, value in
                            zip(service["command"], service["command"][1:]) if flag == "-c")
            self.assertEqual("5min", settings["idle_in_transaction_session_timeout"])
            total, reserved = int(settings["max_connections"]), int(settings["reserved_connections"])
            # Robin's pools: queue 16, config store 4, security records 4, SQL auth 8.
            self.assertGreaterEqual(reserved, 32)
            # Capped roles cannot take the slots left for unreserved clients.
            self.assertLess(sum(caps.values()), total - reserved - 3)
            self.assertTrue(any(mount["source"].replace("\\", "/").endswith("/db-init")
                                and mount["target"] == "/docker-entrypoint-initdb.d"
                                for mount in service["volumes"]))


    def test_standby_takes_at_least_the_primary_connection_budget(self):
        # A hot standby with fewer max_connections than its primary stops replaying WAL.
        standby = (SUITE / "etc" / "postgres" / "standby.sh").read_text(encoding="utf-8")
        match = re.search(r"-c max_connections=(\d+)", standby)
        self.assertIsNotNone(match, "standby.sh keeps PostgreSQL's default of 100 connections")
        with DockerFixture() as fixture:
            model = production_model(fixture, overrides={"POSTGRES_BACKUP_DIR": str(fixture.root / "backup")},
                                     postgres_replica=True)
        command = model["services"]["suite-postgres"]["command"]
        settings = dict(value.split("=", 1) for flag, value in zip(command, command[1:]) if flag == "-c")
        self.assertGreaterEqual(int(match.group(1)), int(settings["max_connections"]))
        # Its value is in a mounted script Compose does not watch, so it restarts with the primary.
        self.assertTrue(model["services"]["suite-postgres-standby"]["depends_on"]["suite-postgres"]["restart"])
        for setting in ("reserved_connections", "idle_in_transaction_session_timeout"):
            # A promoted standby keeps the primary's budget until it is restarted as suite-postgres.
            self.assertIn(f"-c {setting}={settings[setting]}", standby)


@unittest.skipUnless(os.environ.get("ROBIN_SUITE_DOCKER_TEST") == "1",
                     "Opt in to isolated Compose model acceptance")
class SuiteWiringTest(unittest.TestCase):
    def test_the_gateway_configuration_comes_from_the_suite_not_from_a_download_cache(self):
        # A path in one user's home folder gives root's Compose, as recovery.py
        # runs it, another configuration hash than the containers have.
        for production, override in ((False, True), (True, True), (True, False)):
            with self.subTest(production=production, override=override), DockerFixture() as fixture:
                model = production_model(fixture, production=production, override_file=override)
                mounts = {mount["target"]: mount for mount in model["services"]["suite-admin-gateway"]["volumes"]}
                mount = mounts["/etc/caddy/Caddyfile"]
                self.assertEqual(fixture.root / ".suite" / "etc" / "admin-gateway" / "Caddyfile",
                                 Path(mount["source"]))
                self.assertTrue(mount["read_only"])
        self.assertTrue((SUITE / "etc" / "admin-gateway" / "Caddyfile").is_file())

    def test_admin_registers_its_own_services_and_this_suites_robin(self):
        for backend in ("dovecot", "cyrus"):
            with self.subTest(backend=backend), DockerFixture() as fixture:
                environment = production_model(fixture, backend)["services"]["suite-admin"]["environment"]
                entries = {entry["serviceId"]: entry
                           for entry in json.loads(environment["FLEET_SERVICES_BOOTSTRAP_JSON"])}
                self.assertEqual({"suite-redis", "suite-postgres", "suite-clamav", "rspamd",
                                  "suite-" + backend, "robin1"}, set(entries))
                self.assertEqual(backend, entries["suite-" + backend]["serviceType"])
                self.assertEqual("robin", entries["robin1"]["serviceType"])
                # Admin reaches a registered Robin's queue and metrics at the addresses registered with it.
                self.assertEqual("http://mta-backend:8090", entries["robin1"]["apiUrl"])
                self.assertEqual("http://mta-backend:8080", entries["robin1"]["metricsUrl"])

    def test_production_webmail_takes_a_private_ca_for_the_mail_certificate(self):
        with DockerFixture() as fixture:
            model = production_model(fixture)
            self.assertIn("mail_tls_ca", {secret["source"]
                                         for secret in model["services"]["suite-roundcube"]["secrets"]})
            # Without MAIL_TLS_CA_FILE, init-secrets.sh's empty CA trusts the image's CAs.
            ca = Path(model["secrets"]["mail_tls_ca"]["file"])
            self.assertEqual(fixture.root / ".suite" / "secrets" / "mail_tls_ca", ca)
            self.assertEqual(0, ca.stat().st_size)
        with DockerFixture() as fixture:
            model = production_model(fixture, overrides={"MAIL_TLS_CA_FILE": str(fixture.root / "mail-ca.crt")})
            self.assertEqual(str(fixture.root / "mail-ca.crt"), model["secrets"]["mail_tls_ca"]["file"])
        # The demo suite verifies no certificate.
        with DockerFixture() as fixture:
            self.assertNotIn("mail_tls_ca", production_model(fixture, production=False).get("secrets", {}))

    def test_production_robin_and_admin_take_a_private_ca_for_modules(self):
        with DockerFixture() as fixture:
            model = production_model(fixture)
            for service in ("suite-robin", "suite-admin"):
                self.assertIn("module_tls_ca", {secret["source"] for secret in model["services"][service]["secrets"]})
            # Without MODULE_TLS_CA_FILE, Admin is given no CA to read and init-secrets.sh's empty one is mounted.
            self.assertEqual("", model["services"]["suite-admin"]["environment"]["NODE_EXTRA_CA_CERTS"])
            ca = Path(model["secrets"]["module_tls_ca"]["file"])
            self.assertEqual(fixture.root / ".suite" / "secrets" / "module_tls_ca", ca)
            self.assertEqual(0, ca.stat().st_size)
        with DockerFixture() as fixture:
            model = production_model(fixture, overrides={"MODULE_TLS_CA_FILE": str(fixture.root / "module-ca.crt")})
            self.assertEqual(str(fixture.root / "module-ca.crt"), model["secrets"]["module_tls_ca"]["file"])
            self.assertEqual("/run/secrets/module_tls_ca",
                             model["services"]["suite-admin"]["environment"]["NODE_EXTRA_CA_CERTS"])
        with DockerFixture() as fixture:
            self.assertNotIn("module_tls_ca", production_model(fixture, production=False).get("secrets", {}))

    def test_production_webmail_trusts_the_private_ca_alone_and_only_when_it_holds_one(self):
        certificate = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n"
        # As the web server's user, which cannot read the empty file init-secrets.sh keeps for root.
        cases = [("", 0o600, False), (certificate, 0o644, True), ("not PEM", 0o644, None)]
        if sys.platform == "linux":
            cases.append((certificate, 0o600, None))
        for content, mode, trusted in cases:
            with self.subTest(content=content[:10], mode=oct(mode)), DockerFixture() as fixture:
                (fixture.root / "des_key").write_text("k" * 24, encoding="utf-8")
                ca = fixture.root / "ca"
                ca.write_text(content, encoding="utf-8")
                ca.chmod(mode)
                result = subprocess.run(
                    ["docker", "run", "--rm", "--user", "33", "--entrypoint", "php",
                     "-e", "MAIL_HOSTNAME=mail.example.test",
                     "-v", f"{SUITE / 'etc' / 'roundcube' / 'production.php'}:/production.php:ro",
                     "-v", f"{fixture.root / 'des_key'}:/run/secrets/roundcube_des_key:ro",
                     "-v", f"{ca}:/run/secrets/mail_tls_ca:ro", "roundcube/roundcubemail:latest",
                     "-r", "require '/production.php'; echo json_encode($config);"],
                    text=True, capture_output=True, timeout=180)
                if trusted is None:
                    self.assertNotEqual(0, result.returncode)
                    self.assertIn("MAIL_TLS_CA_FILE must hold PEM certificates", result.stdout + result.stderr)
                    continue
                self.assertEqual(0, result.returncode, result.stderr)
                config = json.loads(result.stdout)
                for client in ("imap_conn_options", "smtp_conn_options"):
                    options = config[client]["ssl"]
                    self.assertEqual("/run/secrets/mail_tls_ca" if trusted else None, options.get("cafile"))
                    self.assertTrue(options["verify_peer"] and options["verify_peer_name"])
                    self.assertEqual("mail.example.test", options["peer_name"])

    def test_every_volume_an_image_declares_is_mounted(self):
        # Docker adds a volume without a name for any other, which recovery.py refuses to leave out.
        with DockerFixture() as fixture:
            services = production_model(fixture)["services"]
            for name in ("suite-postgres", "suite-redis", "suite-clamav", "suite-rspamd",
                         "suite-roundcube", "suite-dovecot"):
                service = services[name]
                if subprocess.run(["docker", "image", "inspect", service["image"]],
                                  capture_output=True, timeout=60).returncode:
                    run("docker", "pull", "--quiet", service["image"], timeout=900)
                declared = json.loads(run("docker", "image", "inspect", "--format",
                                          "{{json .Config.Volumes}}", service["image"])) or {}
                covered = {mount["target"] for mount in service.get("volumes", [])} | {
                    mount.split(":")[0] for mount in service.get("tmpfs", [])}
                self.assertLessEqual(set(declared), covered, name)


class SuiteConfigurationTest(unittest.TestCase):
    def test_bots_post_to_the_gateways_role_alias(self):
        hosts = re.findall(r'^\s*endpoint: "https?://([^:/"]+)',
                           (SUITE / "cfg" / "bots.json5").read_text(encoding="utf-8"), re.MULTILINE)
        self.assertEqual(["admin-gateway"] * 5, hosts)
        # Each signs in with the suite's own key, which Robin Admin accepts from its first start.
        text = (SUITE / "cfg" / "bots.json5").read_text(encoding="utf-8")
        self.assertEqual(5, len(re.findall(r'^\s*authType: "bearer",$', text, re.MULTILINE)))
        self.assertEqual(5, len(re.findall(r'^\s*authValue: "\{\$secret:ROBIN_ADMIN_INGEST_API_KEY\}",$', text, re.MULTILINE)))
        # The name Robin Admin's gateway certificate and site cover.
        self.assertIn("admin-gateway:3443",
                      (SUITE / "etc" / "admin-gateway" / "Caddyfile").read_text(encoding="utf-8"))

    def test_the_mailbox_copy_runs_as_root_with_no_more_than_reading_its_secrets(self):
        import yaml

        services = yaml.safe_load((SUITE / "migration" / "compose.yaml").read_text(encoding="utf-8"))["services"]
        self.assertEqual("0:0", services["imapsync"]["user"])
        self.assertEqual(["ALL"], services["imapsync"]["cap_drop"])
        self.assertEqual(["DAC_READ_SEARCH"], services["imapsync"]["cap_add"])
        self.assertEqual(["no-new-privileges:true"], services["imapsync"]["security_opt"])

    def test_the_mailbox_copy_loads_neither_the_demo_certificate_nor_the_operators(self):
        import yaml

        migration = SUITE / "migration"
        source = yaml.safe_load((migration / "compose.yaml").read_text(encoding="utf-8"))["services"]["migration-dovecot"]
        # Production has no etc/dovecot/certs, which the suite's own certificate settings name.
        self.assertIn("./dovecot-migration-tls.conf:/etc/dovecot/conf.d/10-ssl-certificates.conf:ro", source["volumes"])
        settings = (migration / "dovecot-migration-tls.conf").read_text(encoding="utf-8")
        script = (migration / "dovecot-source.sh").read_text(encoding="utf-8")
        for name in ("imap.crt", "imap.key"):
            self.assertIn(f"/run/migration/{name}", settings)
            self.assertIn(f"/run/migration/{name}", script)
        self.assertIn("/run/migration", source["tmpfs"])

    def test_the_mailbox_copy_leaves_out_folders_that_other_users_share(self):
        # Dovecot lists them under this prefix, and the copy would make them the user's own.
        namespaces = (SUITE / "etc" / "dovecot" / "conf.d" / "20-namespaces.conf").read_text(encoding="utf-8")
        self.assertIn("prefix = Shared/$user/", namespaces)
        self.assertIn("--exclude '^Shared(/|$)'",
                      (SUITE / "migration" / "migrate-mailboxes.sh").read_text(encoding="utf-8"))

    def test_production_webmail_marks_its_session_cookie_secure(self):
        # Behind the operator's HTTPS proxy Roundcube sees plain HTTP, and would leave Secure off.
        self.assertIn("$config['use_https'] = true;",
                      (SUITE / "etc" / "roundcube" / "production.php").read_text(encoding="utf-8"))

    def test_webmails_one_address_may_submit_for_many_users(self):
        for folder in ("cfg", "cfg-production"):
            text = (SUITE / folder / "server.json5").read_text(encoding="utf-8")
            inbound = text[text.index("smtpConfig: {"):text.index("secureConfig: {")]
            submission = text[text.index("submissionConfig: {"):]
            for setting, more in (("maxConnectionsPerIp", 2), ("maxConnectionsPerWindow", 4)):
                one, webmail = (int(re.search(setting + r": (\d+)", block).group(1))
                                for block in (inbound, submission))
                self.assertGreaterEqual(webmail, more * one, (folder, setting))
            workers = int(re.search(r"maximumPoolSize: (\d+)", submission).group(1))
            open_per_ip = int(re.search(r"maxConnectionsPerIp: (\d+)", submission).group(1))
            self.assertLessEqual(5 * open_per_ip, workers, "A few addresses must not take every worker")


class SuiteUserHintsTest(unittest.TestCase):
    """init-secrets.sh leaves the secrets folder to root; what a normal user is then told."""

    def test_compose_commands_are_documented_from_the_suite_folder(self):
        # Compose looks up COMPOSE_FILE's relative names in the current directory, not in
        # --project-directory, so from the checkout root the production file list is not found.
        root = SUITE.parent
        paths = [root / "readme.md", *(root / "doc").rglob("*.md"), *SUITE.glob("*.sh"),
                 *(path for path in (root / "examples").rglob("*") if path.suffix in (".md", ".yml", ".yaml"))]
        for path in paths:
            for line in path.read_text(encoding="utf-8").splitlines():
                if "compose" in line:
                    self.assertNotRegex(line, r"--project-directory[ =,]+\S*\.suite", path)

    @unittest.skipUnless(os.name == "posix" and os.geteuid() == 0, "Requires Linux root")
    def test_a_normal_user_is_told_to_use_sudo(self):
        with DockerFixture() as fixture:
            suite = fixture.root / ".suite"
            (suite / "migration").mkdir(parents=True)
            os.chmod(fixture.root, 0o755)
            for name in ("init-secrets.sh", "migration/migrate-mailboxes.sh"):
                shutil.copyfile(SUITE / name, suite / name)
            run(bash(), str(suite / "init-secrets.sh"))
            tools = fixture.root / "bin"
            tools.mkdir()
            # suite-dovecot is stopped, and the other two run.
            (tools / "docker").write_text('#!/bin/sh\ncase "$*" in *suite-dovecot) echo false ;; *) echo true ;; esac\n')
            (tools / "docker").chmod(0o755)
            for name in ("init-secrets.sh", "migration/migrate-mailboxes.sh"):
                with self.subTest(script=name):
                    result = subprocess.run([bash(), str(suite / name)], user=65534, group=65534, extra_groups=[],
                                            env={"PATH": f"{tools}:{os.environ['PATH']}"},
                                            capture_output=True, text=True, timeout=30)
                    self.assertEqual(1, result.returncode)
                    self.assertIn(f"sudo bash {suite / name}", result.stderr)
                    self.assertNotIn("Operation not permitted", result.stderr)


class InitSuiteTest(unittest.TestCase):
    def test_production_refuses_unknown_database_state_before_writes(self):
        with DockerFixture() as fixture:
            suite = fixture.root / ".suite"
            suite.mkdir()
            script = suite / "init-suite.sh"
            shutil.copyfile(SUITE / script.name, script)
            with self.assertRaises(subprocess.CalledProcessError) as refused:
                run(bash(), "-c", 'docker() { return 73; }; source "$1" --production',
                    "fixture", str(script))
            self.assertIn("Cannot inspect existing PostgreSQL state", refused.exception.stderr)
            self.assertFalse((fixture.root / "log").exists())

    def test_missing_or_extra_mode_is_refused_before_initializing(self):
        for arguments in ([], ["--demo", "--production"]):
            with self.subTest(arguments=arguments), DockerFixture() as fixture:
                script = fixture.root / "init-suite.sh"
                shutil.copyfile(SUITE / script.name, script)
                with self.assertRaises(subprocess.CalledProcessError) as refused:
                    run(bash(), str(script), *arguments)
                self.assertEqual(2, refused.exception.returncode)
                self.assertIn("Usage:", refused.exception.stderr)
                self.assertFalse((fixture.root / "etc").exists())

    def test_production_initialization_refuses_existing_database_before_writes(self):
        with DockerFixture() as fixture:
            suite = fixture.root / ".suite"
            suite.mkdir()
            script = suite / "init-suite.sh"
            shutil.copyfile(SUITE / script.name, script)
            with self.assertRaises(subprocess.CalledProcessError) as refused:
                run(bash(), "-c", 'docker() { echo suite-postgres-data; }; source "$1" --production',
                    "fixture", str(script))
            self.assertIn("not a production migration", refused.exception.stderr)
            self.assertFalse((fixture.root / "log").exists())

    def test_the_network_robin_admin_declares_external_is_created_once(self):
        for exists in (False, True):
            with self.subTest(exists=exists), DockerFixture() as fixture:
                suite = fixture.root / ".suite"
                suite.mkdir()
                script = suite / "init-suite.sh"
                shutil.copyfile(SUITE / script.name, script)
                calls = fixture.root / "calls"
                run(bash(), "-c",
                    'docker() { echo "$*" >> "$CALLS"; [ "$1 $2" != "network inspect" ] || return "$MISSING"; }; '
                    'chown() { :; }; script="$1"; set -- --production; source "$script"', "fixture", str(script),
                    env={**os.environ, "CALLS": calls.as_posix(), "MISSING": "0" if exists else "1"})
                self.assertEqual([] if exists else ["network create suite"],
                                 [call for call in calls.read_text().splitlines() if "create" in call])

    @unittest.skipUnless(os.name == "posix" and os.geteuid() == 0, "Requires Linux root")
    def test_services_without_root_own_their_folders(self):
        for mode in ("--demo", "--production"):
            with self.subTest(mode=mode), DockerFixture() as fixture:
                suite = fixture.root / ".suite"
                suite.mkdir()
                shutil.copyfile(SUITE / "init-suite.sh", suite / "init-suite.sh")
                run(bash(), "-c", 'docker() { :; }; set -- "$1" "$2"; source "$1" "$2"',
                    "fixture", str(suite / "init-suite.sh"), mode)
                for name, owner in (("log/rspamd", 11333), ("log/rspamd-2", 11333), ("store/dovecot", 5000)):
                    self.assertEqual(owner, (fixture.root / name).stat().st_uid, name)
