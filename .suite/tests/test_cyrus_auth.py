import base64
import imaplib
import json
import os
import re
import shutil
import socket
import ssl
import subprocess
import time
import unittest
from contextlib import contextmanager

from docker_fixture import DockerFixture, SUITE, run


@unittest.skipUnless(os.environ.get("ROBIN_SUITE_DOCKER_TEST") == "1",
                     "Opt in to isolated Docker acceptance")
class CyrusApiAuthDockerTest(unittest.TestCase):
    def test_proxy_and_pam_authenticate_to_protected_robin_callbacks(self):
        with DockerFixture() as fixture:
            for name in ("entrypoint.sh", "robin-auth.sh"):
                shutil.copyfile(SUITE / "cyrus" / name, fixture.root / name)
                (fixture.root / name).chmod(0o755)
            for name in ("imapd.conf", "cyrus.conf"):
                shutil.copyfile(SUITE / "etc" / "cyrus" / name, fixture.root / name)
            credential = "fixture:" + fixture.password
            password = fixture.root / "admin-password"
            password.write_bytes((fixture.password + "\n").encode())
            backend = {
                "image": os.environ.get("ROBIN_TEST_CYRUS_AUTH_IMAGE", "robin-suite-cyrus:local"),
                "pull_policy": "never", "mem_limit": "256m", "memswap_limit": "256m",
                "cpus": 0.5, "pids_limit": 128,
                "environment": {"ROBIN_API_AUTH": credential},
                "volumes": [
                    f"{fixture.root / 'entrypoint.sh'}:/usr/local/bin/suite-cyrus-entrypoint:ro",
                    f"{fixture.root / 'robin-auth.sh'}:/usr/local/bin/robin-auth:ro",
                    f"{fixture.root / 'imapd.conf'}:/etc/imapd.conf:ro",
                    f"{fixture.root / 'cyrus.conf'}:/etc/cyrus.conf:ro",
                    f"{password}:/run/secrets/cyrus_admin_password:ro",
                    "mail:/var/lib/cyrus", "logs:/var/log"],
                "networks": {"backend": {"aliases": ["mailbox-backend"]}},
                "healthcheck": {"test": ["CMD", "nc", "-z", "127.0.0.1", "143"],
                                "interval": "1s", "timeout": "5s", "retries": 30},
            }
            fixture.config["services"]["cyrus"] = backend
            fixture.config["volumes"].update({"mail": {}, "logs": {}})
            fixture.start()

            def address_of(name):
                identity = run(*fixture.command, "ps", "-q", name).strip()
                state = json.loads(run("docker", "inspect", identity))[0]
                return next(iter(state["NetworkSettings"]["Networks"].values()))["IPAddress"]

            address = address_of("cyrus")
            token = base64.b64encode(credential.encode()).decode()
            nginx = fixture.root / "nginx.conf"
            nginx.write_text((SUITE / "etc" / "imap-proxy" / "nginx.conf").read_text().replace(
                "worker_processes auto;", "worker_processes 1;"), encoding="utf-8")
            callbacks = fixture.root / "robin.conf"
            callbacks.write_text("""
worker_processes 1;
events {}
http {
    access_log off;
    server {
        listen 8090;
        if ($http_authorization != "Basic TOKEN") { return 401; }
        location = /mail/proxy-auth {
            add_header Auth-Status OK;
            add_header Auth-Server ADDRESS;
            add_header Auth-Port 143;
            add_header Auth-User alice@example.test;
            return 200;
        }
        location = /users/authenticate {
            return 200 '{"authenticated":true}';
        }
    }
}
""".replace("TOKEN", token).replace("ADDRESS", address), encoding="utf-8")
            start = fixture.root / "proxy-start.sh"
            shutil.copyfile(SUITE / "etc" / "imap-proxy" / "start.sh", start)
            tls = fixture.root / "tls"
            tls.mkdir()
            certificate = tls / "fullchain.pem"
            key = tls / "privkey.pem"
            run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                "-subj", "/CN=localhost", "-addext", "subjectAltName=IP:127.0.0.1",
                "-set_serial", "101",
                "-keyout", str(key), "-out", str(certificate))
            # Robin's callbacks, served from another container so the proxy has to look Robin up.
            robin = {
                "image": os.environ.get("ROBIN_TEST_NGINX_IMAGE", "nginx:alpine"),
                "pull_policy": "never", "mem_limit": "64m", "memswap_limit": "64m",
                "cpus": 0.5, "pids_limit": 32,
                "networks": {"backend": {"aliases": ["mta-backend"]}},
                "volumes": [f"{callbacks}:/etc/nginx/nginx.conf:ro"],
                "healthcheck": {"test": ["CMD", "nc", "-z", "127.0.0.1", "8090"],
                                "interval": "1s", "timeout": "5s", "retries": 30},
            }
            fixture.config["services"]["robin"] = robin
            fixture.config["networks"]["edge"] = {}
            proxy = {
                "image": os.environ.get("ROBIN_TEST_NGINX_IMAGE", "nginx:alpine"),
                "pull_policy": "never", "mem_limit": "64m", "memswap_limit": "64m",
                "cpus": 0.5, "pids_limit": 32, "command": ["sh", "/etc/nginx/suite-start.sh"],
                "environment": {"ROBIN_API_AUTH": credential, "MAIL_TLS_PROFILE": "production"},
                "networks": {"backend": {}, "edge": {}},
                "ports": [{"target": 993, "host_ip": "127.0.0.1"}],
                "volumes": [f"{nginx}:/etc/nginx/nginx.conf:ro",
                            f"{start}:/etc/nginx/suite-start.sh:ro",
                            f"{tls}:/run/mail-tls:ro"],
                "healthcheck": {"test": ["CMD", "nc", "-z", "127.0.0.1", "993"],
                                "interval": "1s", "timeout": "5s", "retries": 30},
            }
            fixture.config["services"]["proxy"] = proxy
            fixture.start()
            context = ssl.create_default_context(cafile=str(certificate))

            def connect():
                port = run(*fixture.command, "port", "proxy", "993").strip().rsplit(":", 1)[1]
                return imaplib.IMAP4_SSL("127.0.0.1", int(port), ssl_context=context, timeout=15)

            with connect() as client:
                self.assertEqual("OK", client.login("alias@example.test", "synthetic-mailbox-password")[0])
                self.assertEqual("65", client.sock.getpeercert()["serialNumber"])
            # Robin comes back at another address: a new container takes its name, then the old one stops.
            fixture.config["services"]["robin-next"] = robin
            fixture.start()
            self.assertNotEqual(address_of("robin"), address_of("robin-next"))
            run(*fixture.command, "stop", "robin")
            for attempt in range(30):
                try:
                    with connect() as client:
                        client.login("alias@example.test", "synthetic-mailbox-password")
                    break
                except (imaplib.IMAP4.error, OSError):
                    time.sleep(1)
            else:
                self.fail("Logins did not reach Robin at its new address")
            previous = certificate.read_text()
            renewed_certificate = tls / "renewed.pem"
            renewed_key = tls / "renewed.key"
            run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                "-subj", "/CN=localhost", "-addext", "subjectAltName=IP:127.0.0.1",
                "-set_serial", "102", "-keyout", str(renewed_key), "-out", str(renewed_certificate))
            renewed_certificate.replace(certificate)
            renewed_key.replace(key)
            context = ssl.create_default_context(cafile=str(certificate))
            context.load_verify_locations(cadata=previous)
            run(*fixture.command, "exec", "-T", "proxy", "nginx", "-t")
            run(*fixture.command, "exec", "-T", "proxy", "nginx", "-s", "reload")
            for attempt in range(20):
                with connect() as client:
                    serial = client.sock.getpeercert()["serialNumber"]
                if serial == "66":
                    break
                time.sleep(0.1)
            self.assertEqual("66", serial, "Renewed directory-mounted certificate was not served after reload")
            context = ssl.create_default_context(cafile=str(certificate))
            with connect() as client:
                self.assertEqual("OK", client.login("alias@example.test", "synthetic-mailbox-password")[0])
            with self.assertRaises(subprocess.CalledProcessError) as refused:
                run(*fixture.command, "exec", "-T", "proxy", "env", "MAIL_TLS_PROFILE=unknown",
                    "sh", "/etc/nginx/suite-start.sh")
            self.assertIn("Unknown MAIL_TLS_PROFILE", refused.exception.stderr)
            shutil.copyfile(certificate, tls / "imap.crt")
            shutil.copyfile(key, tls / "imap.key")
            certificate.unlink()
            key.unlink()
            proxy["environment"].pop("MAIL_TLS_PROFILE")
            fixture.start()
            with connect() as client:
                self.assertEqual("OK", client.login("alias@example.test", "synthetic-mailbox-password")[0])
                self.assertEqual("66", client.sock.getpeercert()["serialNumber"])
            run(*fixture.command, "exec", "-T", "cyrus", "env", "ROBIN_API_AUTH=wrong:wrong",
                "ROBIN_API_AUTH_HEADER_FILE=/tmp/wrong-api-header", "/usr/local/bin/robin-auth", "--init")
            with self.assertRaises(subprocess.CalledProcessError):
                run(*fixture.command, "exec", "-T", "cyrus", "env", "PAM_USER=alice@example.test",
                    "ROBIN_API_AUTH_HEADER_FILE=/tmp/wrong-api-header", "/usr/local/bin/robin-auth",
                    "http://mta-backend:8090/users/authenticate", input="synthetic-mailbox-password")
            proxy["environment"]["ROBIN_API_AUTH"] = "wrong:wrong"
            fixture.start()
            client = connect()
            try:
                with self.assertRaises(imaplib.IMAP4.error):
                    client.login("alias@example.test", "synthetic-mailbox-password")
            finally:
                client.shutdown()
            for name, memory, pids in (("cyrus", 256 * 1024 ** 2, 128),
                                       ("proxy", 64 * 1024 ** 2, 32)):
                identity = run(*fixture.command, "ps", "-q", name).strip()
                state = json.loads(run("docker", "inspect", identity))[0]
                self.assertEqual("healthy", state["State"]["Health"]["Status"])
                self.assertFalse(state["State"]["OOMKilled"])
                self.assertEqual(memory, state["HostConfig"]["Memory"])
                self.assertEqual(memory, state["HostConfig"]["MemorySwap"])
                self.assertEqual(500_000_000, state["HostConfig"]["NanoCpus"])
                self.assertEqual(pids, state["HostConfig"]["PidsLimit"])


@unittest.skipUnless(os.environ.get("ROBIN_SUITE_DOCKER_TEST") == "1",
                     "Opt in to isolated Docker acceptance")
class ImapProxyConnectionCapDockerTest(unittest.TestCase):
    image = os.environ.get("ROBIN_TEST_NGINX_IMAGE", "nginx:alpine")
    configuration = SUITE / "etc" / "imap-proxy" / "nginx.conf"

    @contextmanager
    def proxy(self, fixture, *arguments):
        """Starts the proxy on a public network; yields its container, its network and its certificate."""
        tls = fixture.root / "tls"
        tls.mkdir()
        certificate = tls / "fullchain.pem"
        run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
            "-subj", "/CN=localhost", "-addext", "subjectAltName=IP:127.0.0.1",
            "-keyout", str(tls / "privkey.pem"), "-out", str(certificate))
        (tls / "privkey.pem").chmod(0o644)
        network, proxy = fixture.project + "-public", fixture.project + "-proxy"
        limits = ["--memory", "128m", "--cpus", "1", "--pids-limit", "64",
                  "--security-opt", "no-new-privileges:true"]
        try:
            # A documentation range outside the private ranges the proxy leaves uncapped.
            run("docker", "network", "create", "--subnet", "198.51.100.0/24", network)
            run("docker", "run", "-d", "--name", proxy, "--network", network, "--ip", "198.51.100.10",
                "--add-host", "mta-backend:127.0.0.1", "-p", "127.0.0.1::993", *limits, *arguments,
                "-e", "ROBIN_API_AUTH=fixture:" + fixture.password, "-e", "MAIL_TLS_PROFILE=production",
                "--mount", f"type=bind,src={self.configuration},dst=/etc/nginx/nginx.conf,readonly",
                "--mount", f"type=bind,src={SUITE / 'etc' / 'imap-proxy' / 'start.sh'},"
                           "dst=/etc/nginx/suite-start.sh,readonly",
                "--mount", f"type=bind,src={tls},dst=/run/mail-tls,readonly",
                self.image, "sh", "/etc/nginx/suite-start.sh")
            for _ in range(50):
                if subprocess.run(["docker", "exec", proxy, "nc", "-z", "127.0.0.1", "993"],
                                  capture_output=True).returncode == 0:
                    break
                time.sleep(0.2)
            else:
                self.fail("Proxy did not listen:\n" + run("docker", "logs", proxy))
            yield proxy, network, certificate
        finally:
            subprocess.run(["docker", "rm", "-f", proxy], capture_output=True)
            subprocess.run(["docker", "network", "rm", network], capture_output=True)

    def test_one_public_address_is_capped_and_tls_still_reaches_the_mail_listener(self):
        match = re.search(r"limit_conn imap_per_address (\d+);", self.configuration.read_text())
        limit = int(match.group(1)) if match else 50
        with DockerFixture() as fixture, self.proxy(fixture) as (proxy, network, certificate):
            port = int(run("docker", "port", proxy, "993/tcp").splitlines()[0].rsplit(":", 1)[1])
            context = ssl.create_default_context(cafile=str(certificate))
            with socket.create_connection(("127.0.0.1", port), timeout=10) as raw, \
                    context.wrap_socket(raw, server_hostname="127.0.0.1") as client:
                self.assertTrue(client.recv(256).startswith(b"* OK"))
            # Each held connection is a sleep and an nc process.
            run("docker", "run", "--rm", "--network", network, "--ip", "198.51.100.20",
                "--memory", "128m", "--cpus", "1", "--pids-limit", str(4 * limit + 64),
                "--security-opt", "no-new-privileges:true", "--entrypoint", "sh", self.image, "-c",
                f"for i in $(seq {limit + 5}); do sleep 3 | nc 198.51.100.10 993 >/dev/null 2>&1 & done; wait")
            logs = subprocess.run(["docker", "logs", proxy], capture_output=True, text=True)
            self.assertEqual(5, (logs.stdout + logs.stderr).count(
                'limiting connections by zone "imap_per_address"'))

    def test_the_worker_may_open_a_file_for_each_of_its_connections(self):
        connections = int(re.search(r"worker_connections (\d+);", self.configuration.read_text()).group(1))
        # Where Docker does not raise it, a container starts with room for 1024 open files.
        with DockerFixture() as fixture, self.proxy(fixture, "--ulimit", "nofile=1024:524288") as (proxy, _, _):
            files = run("docker", "exec", proxy, "sh", "-c",
                        "grep 'Max open files' /proc/$(pgrep -f '^nginx: worker' | head -n 1)/limits")
            self.assertGreaterEqual(int(files.split()[3]), connections)
