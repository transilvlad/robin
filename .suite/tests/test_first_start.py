import json
import os
import shutil
import subprocess
import unittest

from docker_fixture import DockerFixture, SUITE, run
from test_compose import production_model

IMAGE = os.environ.get("ROBIN_TEST_SUITE_POSTGRES_IMAGE", "postgres:18")

# The users the suite's containers run as, and the secret files each reads itself.
# Every other file is read by a container's root user alone.
READERS = {
    "11333": {"rspamd_controller.inc", "rspamd_redis.inc"},
    "33": {"roundcube_des_key"},
    "1000": {"robin_admin_dkim_api_key", "robin_admin_ingest_api_key", "rspamd_controller_password", "rspamd_enable_password"},
    # PostgreSQL on Debian and Alpine, ClamAV, Dovecot, and a user of no service.
    "999": set(), "70": set(), "100": set(), "5000": set(), "65534": set(),
}


@unittest.skipUnless(os.environ.get("ROBIN_SUITE_DOCKER_TEST") == "1",
                     "Opt in to isolated Docker acceptance")
class SecretFileReadersDockerTest(unittest.TestCase):
    """Runs init-secrets.sh inside a container, whose file system has Linux owners on every host."""

    def container(self, script):
        with DockerFixture() as fixture:
            source = fixture.root / "init-secrets.sh"
            source.write_bytes((SUITE / source.name).read_bytes().replace(b"\r\n", b"\n"))
            return run("docker", "run", "--rm", "--network", "none", "--memory", "128m",
                       "--name", fixture.project + "-secrets", "--entrypoint", "bash",
                       "--mount", f"type=bind,src={source},dst=/init-secrets.sh,readonly",
                       IMAGE, "-euc", "mkdir -m 755 /suite; cp /init-secrets.sh /suite/;" + script)

    def readable(self, output):
        found = {user: set() for user in READERS}
        for line in output.splitlines():
            if line.startswith("read "):
                _, user, name = line.split()
                found[user].add(name)
        return found

    # Compose mounts each file on its own, so the folder's mode does not count in a container.
    PROBE = """
        cp -a /suite/secrets /mounted; chmod 755 /mounted
        for user in %s; do for file in /mounted/*; do
            if setpriv --reuid "$user" --regid "$user" --clear-groups test -r "$file"; then
                echo "read $user ${file##*/}"; fi; done; done
        stat -c 'folder %%a' /suite/secrets
    """ % " ".join(READERS)

    def test_each_secret_is_readable_by_the_service_user_that_needs_it_and_no_other(self):
        output = self.container("bash /suite/init-secrets.sh >&2;" + self.PROBE)
        self.assertEqual(READERS, self.readable(output))
        self.assertIn("folder 700", output)

    def test_rerun_repairs_an_existing_install_without_changing_a_value(self):
        output = self.container("""
            bash /suite/init-secrets.sh >&2
            chown 0:0 /suite/secrets/*; chmod 600 /suite/secrets/*; chmod 755 /suite/secrets
            before="$(sha256sum /suite/secrets/*)"
            bash /suite/init-secrets.sh >&2
            [ "$before" = "$(sha256sum /suite/secrets/*)" ]
        """ + self.PROBE)
        self.assertEqual(READERS, self.readable(output))
        self.assertIn("folder 700", output)

    def test_a_user_who_cannot_give_files_away_is_told_to_rerun_as_root(self):
        output = self.container("""
            chown 65534:65534 /suite
            if setpriv --reuid 65534 --regid 65534 --clear-groups bash /suite/init-secrets.sh 2>/tmp/errors
            then echo accepted; fi
            grep -c 'sudo bash /suite/init-secrets.sh' /tmp/errors
            bash /suite/init-secrets.sh >&2
        """ + self.PROBE)
        self.assertEqual("1", output.splitlines()[0])
        expected = {**READERS, "65534": self.readable(output)["65534"]}
        self.assertEqual(expected, self.readable(output))

    def test_rerun_as_root_takes_over_the_files_a_normal_user_left(self):
        # A container's root with no capabilities reads only root's own files.
        output = self.container("""
            chown 65534:65534 /suite
            setpriv --reuid 65534 --regid 65534 --clear-groups bash /suite/init-secrets.sh 2>/dev/null || true
            before="$(cd /suite/secrets && sha256sum postgres_password s3_secret_key garage_rpc_secret)"
            stat -c 'before %u' /suite/secrets/s3_secret_key
            bash /suite/init-secrets.sh >&2
            [ "$before" = "$(cd /suite/secrets && sha256sum postgres_password s3_secret_key garage_rpc_secret)" ]
            for name in postgres_password s3_access_key s3_secret_key garage_rpc_secret rspamd_controller.inc; do
                stat -c "owner %u $name" "/suite/secrets/$name"
            done
        """)
        self.assertIn("before 65534", output)
        self.assertEqual(["owner 0 " + name for name in (
            "postgres_password", "s3_access_key", "s3_secret_key", "garage_rpc_secret", "rspamd_controller.inc")],
            [line for line in output.splitlines() if line.startswith("owner ")])

    def test_a_directory_docker_left_for_a_ca_file_is_refused_with_the_way_out(self):
        for name in ("mail_tls_ca", "module_tls_ca", "postgres_backup_s3_ca"):
            with self.subTest(name=name):
                output = self.container(f"""
                    mkdir -p /suite/secrets/{name}
                    if bash /suite/init-secrets.sh 2>/tmp/errors; then echo accepted; fi
                    grep -c 'not a regular file: /suite/secrets/{name}' /tmp/errors
                    grep -c 'remove it and rerun' /tmp/errors
                    test -d /suite/secrets/{name} && echo kept
                """)
                self.assertEqual(["1", "1", "kept"], output.split())


@unittest.skipUnless(os.environ.get("ROBIN_SUITE_DOCKER_TEST") == "1",
                     "Opt in to isolated Docker acceptance")
class PostgresFirstStartDockerTest(unittest.TestCase):
    """The suite's own entrypoint, database scripts and secret files on an empty volume."""

    def prepare(self, fixture, production=True):
        source = production_model(fixture, production=production)["services"]["suite-postgres"]
        suite = fixture.root / ".suite"
        for folder in ("db-init", "db-init-production", "migration"):
            shutil.copytree(SUITE / folder, suite / folder)
        shutil.copyfile(SUITE / "postgres-entrypoint.sh", suite / "postgres-entrypoint.sh")
        logs = fixture.root / "log" / "postgres"
        logs.mkdir(parents=True)
        volumes = ["database:/var/lib/postgresql"]
        for mount in source["volumes"]:
            if mount["type"] == "bind":
                volumes.append(f"{mount['source']}:{mount['target']}" + (":ro" if mount.get("read_only") else ""))
        for secret in source["secrets"]:
            volumes.append(f"{suite / 'secrets' / secret['source']}:/run/secrets/{secret['source']}:ro")
        fixture.config["volumes"]["database"] = {}
        fixture.config["services"]["postgres"] = {
            "image": IMAGE, "entrypoint": source["entrypoint"], "command": source["command"],
            "environment": {**source["environment"], "POSTGRES_INITDB_ARGS": "--no-sync"},
            "volumes": volumes, "networks": ["backend"],
            "mem_limit": "512m", "cpus": 1, "pids_limit": 128, "shm_size": "128m",
            "healthcheck": {"test": source["healthcheck"]["test"],
                            "interval": "1s", "timeout": "5s", "retries": 60},
        }
        return suite

    def test_an_empty_volume_becomes_a_complete_database(self):
        for production in (False, True):
            with self.subTest(production=production), DockerFixture() as fixture:
                self.prepare(fixture, production)
                fixture.start()
                self.assertEqual("5", fixture.sql(
                    "SELECT count(*) FROM pg_roles WHERE rolname LIKE 'robin\\_%';").strip())
                self.assertEqual("0" if production else "3", fixture.sql("SELECT count(*) FROM users;").strip())
                self.assertEqual("", run(*fixture.command, "exec", "-T", "postgres", "sh", "-c",
                                         "ls -A /dev/shm/suite-db-init; ls /var/lib/postgresql | grep unfinished || true"))
                run(*fixture.command, "restart", "postgres")
                fixture.start()

    def test_missing_settings_are_reported_before_a_database_is_created(self):
        with DockerFixture() as fixture:
            suite = self.prepare(fixture)
            secret = suite / "secrets" / "mta_db_password"
            value = secret.read_bytes()
            secret.write_bytes(b"short\n")
            environment = fixture.config["services"]["postgres"]["environment"]
            monitor, environment["MONITOR_DB_PASSWORD"] = environment["MONITOR_DB_PASSWORD"], "short"
            with self.assertRaises(RuntimeError) as refused:
                fixture.start()
            for text in ("secrets/mta_db_password must be", "MONITOR_DB_PASSWORD in .suite/.env must",
                         "No database was created"):
                self.assertIn(text, str(refused.exception))
            secret.write_bytes(value)
            environment["MONITOR_DB_PASSWORD"] = monitor
            fixture.start()
            self.assertEqual("1", fixture.sql("SELECT count(*) FROM pg_tables WHERE tablename='users';").strip())

    MARK = "/var/lib/postgresql/suite-init-unfinished"
    REFUSED = "Not starting /var/lib/postgresql/18/docker: the first start, which created it, stopped"

    def fail_first_start(self, fixture, suite):
        """A first start whose last SQL script fails, then with that script corrected."""
        script = suite / "db-init" / "04-connection-limits.sql"
        original = script.read_bytes()
        script.write_bytes(b"SELECT 1/0;\n")
        with self.assertRaises(RuntimeError):
            fixture.start()
        script.write_bytes(original)

    def in_volume(self, fixture, script):
        """Runs a script as root on the stopped database's volume, outside the suite's entrypoint."""
        run(*fixture.command, "stop", "--timeout", "30", "postgres")
        return run("docker", "run", "--rm", "--network", "none", "--memory", "256m",
                   "--name", fixture.project + "-volume", "--entrypoint", "bash",
                   "--mount", f"type=volume,src={fixture.project}_database,dst=/var/lib/postgresql",
                   IMAGE, "-euc", script)

    def users(self, fixture):
        return fixture.sql("SELECT count(*) FROM users;").strip()

    def test_a_database_whose_scripts_failed_is_refused_with_a_way_to_check_it(self):
        with DockerFixture() as fixture:
            suite = self.prepare(fixture, production=False)
            self.fail_first_start(fixture, suite)
            container = run(*fixture.command, "ps", "--all", "--quiet", "postgres").strip()
            self.assertNotIn("suite-db-init", run("docker", "diff", container))
            # The cause is corrected, but the image would skip every script of this database.
            with self.assertRaises(RuntimeError) as refused:
                fixture.start()
            message = str(refused.exception)
            for text in (self.REFUSED, "Nothing has been removed", "in the checkout's .suite folder",
                         "docker compose stop suite-postgres",
                         "docker compose run --rm --no-deps suite-postgres check-data"):
                self.assertIn(text, message)
            for text in ("never used", "volume rm", "remove this container"):
                self.assertNotIn(text, message)
            run(*fixture.command, "stop", "postgres")
            checked = run(*fixture.command, "run", "--rm", "--no-deps", "postgres", "check-data")
            self.assertIn("robin users 3\n", checked)
            self.assertIn("robin robin_config_store 0\n", checked)
            self.assertIn("Checked /var/lib/postgresql/18/docker", checked)
            # Checking changes nothing: still refused, until the operator decides.
            with self.assertRaisesRegex(RuntimeError, self.REFUSED):
                fixture.start()
            run(*fixture.command, "run", "--rm", "--no-deps", "--entrypoint", "rm", "postgres", self.MARK)
            fixture.start()
            self.assertEqual("3", self.users(fixture))
            with self.assertRaises(subprocess.CalledProcessError) as finished:
                run(*fixture.command, "run", "--rm", "--no-deps", "postgres", "check-data")
            self.assertIn("is not marked as unfinished", finished.exception.stderr)

    def test_checking_a_database_says_when_the_listing_is_incomplete(self):
        with DockerFixture() as fixture:
            suite = self.prepare(fixture)
            self.fail_first_start(fixture, suite)
            check = (*fixture.command, "run", "--rm", "--no-deps", "postgres", "check-data")
            self.in_volume(fixture, """gosu postgres pg_ctl -D "$PGDATA" -o "-c listen_addresses=" -w start >/dev/null
                psql -XqU postgres -v ON_ERROR_STOP=1 <<'SQL'
CREATE DATABASE "template mail";
CREATE DATABASE closed;
\\c "template mail"
CREATE TABLE kept (id int);
INSERT INTO kept VALUES (1), (2);
\\c template1
CREATE TABLE early (id int);
INSERT INTO early VALUES (1);
SQL
                gosu postgres pg_ctl -D "$PGDATA" -w stop >/dev/null""")
            checked = run(*check)
            for text in ("template mail kept 2\n", "template1 early 1\n", "Checked /var/lib/postgresql/18/docker"):
                self.assertIn(text, checked)
            self.in_volume(fixture, """gosu postgres pg_ctl -D "$PGDATA" -o "-c listen_addresses=" -w start >/dev/null
                psql -XqU postgres -c "ALTER DATABASE closed ALLOW_CONNECTIONS false"
                gosu postgres pg_ctl -D "$PGDATA" -w stop >/dev/null""")
            with self.assertRaises(subprocess.CalledProcessError) as incomplete:
                run(*check)
            self.assertIn("template mail kept 2\n", incomplete.exception.stdout)
            self.assertNotIn("Checked", incomplete.exception.stdout)
            self.assertIn("is incomplete: not everything could be read, in: closed.", incomplete.exception.stderr)
            self.assertIn("do not remove its volume", incomplete.exception.stderr)

    @unittest.skipUnless(os.name == "posix" and os.geteuid() == 0, "Requires Linux root")
    def test_a_folder_owned_by_root_becomes_a_complete_database(self):
        with DockerFixture() as fixture:
            self.prepare(fixture)
            folder = fixture.root / "database"
            folder.mkdir(mode=0o755)
            service = fixture.config["services"]["postgres"]
            service["volumes"][0] = f"{folder}:/var/lib/postgresql"
            fixture.start()
            self.assertFalse((folder / os.path.basename(self.MARK)).exists())
            run(*fixture.command, "restart", "postgres")
            fixture.start()
            self.assertEqual("5", fixture.sql(
                "SELECT count(*) FROM pg_roles WHERE rolname LIKE 'robin\\_%';").strip())

    def test_an_emptied_volume_starts_in_the_container_whose_first_start_failed(self):
        with DockerFixture() as fixture:
            suite = self.prepare(fixture)
            self.fail_first_start(fixture, suite)
            container = run(*fixture.command, "ps", "--all", "--quiet", "postgres").strip()
            # The failed start's server was killed with the container, so its lock file is still there.
            path = "/var/run/postgresql/.s.PGSQL.5432.lock"
            self.assertIn(".s.PGSQL.5432.lock", run("docker", "diff", container))
            # Whether its process number is taken by then is chance, so leave what always stops a
            # server: the empty file of one killed as it created it.
            stale = fixture.root / "stale.lock"
            stale.touch()
            run("docker", "cp", str(stale), f"{container}:{path}")
            self.in_volume(fixture, "find /var/lib/postgresql -mindepth 1 -delete")
            fixture.start()
            self.assertEqual(container, run(*fixture.command, "ps", "--quiet", "postgres").strip())
            self.assertEqual("5", fixture.sql(
                "SELECT count(*) FROM pg_roles WHERE rolname LIKE 'robin\\_%';").strip())

    def test_a_first_start_interrupted_while_creating_the_database_is_refused(self):
        with DockerFixture() as fixture:
            suite = self.prepare(fixture)
            self.fail_first_start(fixture, suite)
            # Stopped before the image first ran a server: initdb writes PG_VERSION early.
            self.in_volume(fixture, 'rm "$PGDATA/postmaster.opts"')
            with self.assertRaisesRegex(RuntimeError, self.REFUSED):
                fixture.start()

    def test_another_major_version_by_mistake_leaves_the_database_startable(self):
        with DockerFixture() as fixture:
            suite = self.prepare(fixture, production=False)
            fixture.start()
            fixture.sql("INSERT INTO users (email, password) VALUES ('kept@example.test', 'not-a-login');")
            service = fixture.config["services"]["postgres"]
            # What postgres:19 differs in for the entrypoint: its data has another directory. The
            # start fails there, as that image itself refuses a volume with another version's data.
            service["environment"]["PGDATA"] = "/var/lib/postgresql/19/docker"
            script = suite / "db-init" / "00-create-roles.sh"
            original = script.read_bytes()
            script.write_bytes(b"exit 1\n")
            with self.assertRaises(RuntimeError):
                fixture.start()
            script.write_bytes(original)
            self.assertEqual("", self.in_volume(fixture, f"ls {self.MARK} 2>/dev/null || true"))
            del service["environment"]["PGDATA"]
            fixture.start()
            self.assertEqual("4", self.users(fixture))

    def test_a_mark_is_never_written_beside_data_in_another_layout(self):
        for folder in (".", "data", "17/main"):
            with self.subTest(folder=folder), DockerFixture() as fixture:
                self.prepare(fixture)
                fixture.config["services"]["postgres"]["command"] = ["postgres", "--version"]
                (fixture.root / "compose.json").write_text(json.dumps(fixture.config), encoding="utf-8")
                fixture.created = True
                run(*fixture.command, "create", "postgres")
                self.in_volume(fixture, f"cd /var/lib/postgresql; mkdir -p {folder}; echo 17 > {folder}/PG_VERSION")
                subprocess.run([*fixture.command, "up", "postgres"], capture_output=True, timeout=120)
                self.assertEqual("", self.in_volume(fixture, f"ls {self.MARK} 2>/dev/null || true"))

    def test_a_backup_restored_after_a_failed_first_start_is_started(self):
        # A cold copy, and a base backup, which pgBackRest's restores and standbys are too.
        copies = {
            "cold": 'cp -a "$PGDATA" /var/lib/postgresql/kept',
            "base": 'gosu postgres pg_ctl -D "$PGDATA" -o "-c listen_addresses=" -w start >/dev/null; '
                    "gosu postgres pg_basebackup -D /var/lib/postgresql/kept; "
                    'gosu postgres pg_ctl -D "$PGDATA" -w stop >/dev/null',
        }
        for name, copy in copies.items():
            with self.subTest(copy=name), DockerFixture() as fixture:
                self.prepare(fixture, production=False)
                fixture.start()
                self.in_volume(fixture, copy + f"; rm -rf \"$PGDATA\"; mv /var/lib/postgresql/kept \"$PGDATA\"; "
                                               f'printf "%s\\n" "$PGDATA" > {self.MARK}')
                fixture.start()
                self.assertEqual("3", self.users(fixture))
                self.assertEqual("", self.in_volume(fixture, f"ls {self.MARK} 2>/dev/null || true"))

    def test_a_database_from_before_the_mark_is_started(self):
        with DockerFixture() as fixture:
            fixture.postgres()
            before = fixture.config["services"]["postgres"]
            before["image"] = IMAGE
            fixture.start()
            self.prepare(fixture)
            # An earlier version of the entrypoint left marks that name no directory.
            for mark in (None, f": > {self.MARK}"):
                with self.subTest(mark=mark):
                    if mark:
                        self.in_volume(fixture, mark)
                    fixture.start()
                    self.assertEqual("3", self.users(fixture))

    def test_after_a_failed_first_start_a_fresh_volume_recovers(self):
        with DockerFixture() as fixture:
            suite = self.prepare(fixture)
            self.fail_first_start(fixture, suite)
            run(*fixture.command, "down", "--volumes", "--timeout", "10")
            fixture.start()
            self.assertEqual("5", fixture.sql(
                "SELECT count(*) FROM pg_roles WHERE rolname LIKE 'robin\\_%';").strip())


if __name__ == "__main__":
    unittest.main()
