# Robin MTA

![Robin MTA — Mail server and SMTP tester](doc/splash.svg)

Robin MTA receives, queues and delivers mail. Its test client lets you reproduce a delivery problem, check what reached the mailbox and turn the scenario into a repeatable test. Run the Java application on its own or use it as the mail transport in a self-hosted Robin Suite installation.

## Choose a starting point

| Goal | Start here |
| --- | --- |
| Host mail for your domains | Pair Robin MTA with Cyrus IMAP for a new production installation. Use Robin Admin to manage accounts, inspect queues and investigate delivery problems. |
| Test a mail flow | Describe an SMTP, ESMTP or LMTP exchange in a [JSON5 case](doc/testing/case-smtp.md). Add [IMAP checks](doc/lib/imap.md) or [HTTP assertions](doc/testing/case-http.md) and run repeatable cases in CI. |
| Connect an application | Configure [webhooks](doc/features/webhooks.md) for message processing or use the [server API](doc/features/endpoints.md) to integrate with existing services. |

## Run the standalone application

From the repository root, build with JDK 21 and Maven 3.9 or later. Running the JAR without arguments lists the available modes.

```bash
mvn -B package
java -jar target/robin-jar-with-dependencies.jar
```

Review the [server configuration](doc/user/server.md) before opening listeners. For a client test, substitute a [case file](doc/user/client.md) that targets your own test environment. Run each command separately.

```bash
java -jar target/robin-jar-with-dependencies.jar --server cfg/
java -jar target/robin-jar-with-dependencies.jar --client --json path/to/test.json5
```

## Run the full suite

The [suite guide](doc/developer/robin-suite.md) covers host requirements, DNS, TLS and service configuration. The stack includes Robin Admin, a mailbox backend, Roundcube, PostgreSQL, Redis, ClamAV and Rspamd. To add a scanning service, configure an [external scanner stage](doc/features/external-scanners.md) and choose how the MTA handles its results.

For an isolated demo on a fresh Linux host, copy the template once.

```bash
cp .suite/.env.example .suite/.env
```

Review all required values and set unique secrets and absolute host log paths in `.suite/.env`. Choose `MAILBOX_BACKEND=cyrus` before initialisation to try the recommended production backend. The template defaults to Dovecot. Existing mailboxes require a [planned migration](doc/developer/suite-mailbox-backends.md).

```bash
# With Docker Desktop on Windows or macOS, run the first two without sudo.
sudo bash .suite/init-secrets.sh
sudo bash .suite/init-suite.sh --demo
cd .suite
docker compose up -d --build
docker compose ps
```

Once the services are healthy, open [Robin Admin](https://localhost:3443) and [Roundcube](http://localhost:8888) on the host. Check the domain, mailbox and sender permissions for the primary address and any aliases, then [test delivery](doc/testing/full-suite.md). Keep demo credentials and certificates isolated. Restrict access to Robin Agent because the Docker socket gives it control of the host.

For production, start with the [Compose](examples/docker-compose/README.md) or [Ansible](examples/ansible/README.md) deployment guide. Review [backup, recovery and upgrades](doc/developer/suite-operations.md) and complete the [local mail release checks](doc/testing/local-mail-release.md).

## Documentation

- [Documentation Index](doc/readme.md)
- [Getting Started Guide](doc/user/getting-started.md) - Client and server configuration
- [CLI Reference](doc/user/cli.md)

### Java SMTP, ESMTP and LMTP client

- [Client usage](doc/user/client.md)

### Server

- [Server configuration](doc/user/server.md)
- [DoS Protection](doc/features/dos-protection.md) - Multi-layered defense against SMTP attacks (connection floods, slowloris, command floods).
- [Queue Persistence](doc/features/queue.md) - Configurable queue backends (MapDB, MariaDB, PostgreSQL).
- [HashiCorp Vault](doc/features/vault.md)
- [SMTP webhooks](doc/features/webhooks.md)
- [Endpoints](doc/features/endpoints.md) - HTTP API and JVM metrics.
- [Prometheus Remote Write](doc/features/prometheus.md) - Export metrics to a compatible backend.
- [ClamAV Integration](doc/features/clamav.md) - ClamAV virus scanning integration.
- [Rspamd Integration](doc/features/rspamd.md) - Rspamd spam/phishing detection integration.
- [S3 Storage](doc/features/s3.md) - Keep a copy of received messages in an S3 compatible store.
- [Email Analysis Bots](doc/features/bots.md) - Email and infrastructure analysis bots.

### Secrets

- [Secrets, magic and Local Secrets File](doc/features/secrets.md)

### Test cases

- [E/SMTP Cases](doc/testing/case-smtp.md)
- [HTTP/S Cases](doc/testing/case-http.md)
- [Magic](doc/features/magic.md)
- [MIME](doc/testing/mime.md)

### Server extensions

- [Plugins](doc/developer/plugin-development.md)
- [Flowchart](doc/developer/flowchart.md)

### Libraries

- [MTA-STS](doc/lib/mta-sts/readme.md) - MTA-STS compliant MX resolver implementation (former MTA-STS library).
- [Dovecot SASL](doc/lib/dovecot-sasl.md) - Dovecot SASL authentication implementation.
- [IMAP helper](doc/lib/imap.md) - Lightweight Jakarta Mail IMAP client.
- [MIME Parsing and Building](doc/lib/mime.md) - Lightweight RFC 2822 email parsing and composition.
- [MIME Header Wrangler](doc/lib/header-wrangler.md) - MIME header content injector for tagging and adding headers.
- [Received Header Builder](doc/lib/received-header.md) - RFC-compliant Received header builder for email tracing.
- [HTTP Request Client](doc/lib/request.md) - Lightweight HTTP request client.

## License

Apache 2.0. See [LICENSE](LICENSE).

## Contributing

Robin MTA was created by **Vlad Marian**. See the [contribution guide](contributing.md) and [code of conduct](code_of_conduct.md) before submitting changes. Include a reproducible test case for mail flow issues and redact credentials and message content.
