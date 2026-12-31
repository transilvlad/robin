# Robin MTA Documentation

Use this index to configure a mail server, write a delivery test or integrate a Robin library.

## Full Suite

For new production installations, pair Robin MTA with Cyrus IMAP. The suite includes Robin Admin for operations and Roundcube for browser access. The template defaults to Dovecot. Select the backend before provisioning mailboxes.

- **[Robin Full Suite](developer/robin-suite.md)** - Architecture, deployment, and configuration
- **[Suite Mailbox Backends](developer/suite-mailbox-backends.md)** - Choosing Dovecot or Cyrus IMAP and planning a migration
- **[Suite Operations](developer/suite-operations.md)** - Backup, restore, upgrades, migration and TLS renewal
- **[Deployment Examples](../examples/docker-compose/README.md)** - Compose and Ansible using the production suite
- **[Full Suite Testing](testing/full-suite.md)** - Integration testing and validation

## Quick Navigation

### Getting Started

- [Getting Started Guide](user/getting-started.md) - Installation and quick start
- [CLI Reference](user/cli.md) - Command-line interface
- [Server configuration](user/server.md) - Running as SMTP server
- [Client usage](user/client.md) - Running as test client

### End Users

**Server Administrators**

- [Server Configuration](user/server.md)
- [Bot Configuration](features/bots.md)
- [Email Analysis Bot Checks](features/email-analysis-checks.md)
- [Bot Examples](features/bot-examples.md)

**Test Engineers**

- [Client Usage](user/client.md)
- [SMTP Test Cases](testing/case-smtp.md)
- [HTTP Assertions](testing/case-http.md)

### Features

- [Message Queue & Relay](features/queue.md)
- [SMTP Proxy](features/proxy.md)
- [Webhooks](features/webhooks.md)
- [Virus Scanning (ClamAV)](features/clamav.md)
- [Spam Scoring (Rspamd)](features/rspamd.md)
- [Scanner Results](features/scanners.md)
- [S3 Storage](features/s3.md) - Copy of received messages in an S3 compatible store
- [External Scanners](features/external-scanners.md) - Ordered stages and recipient-scoped policy
- [HTTP API Endpoints](features/endpoints.md)
- [Prometheus Metrics](features/prometheus.md)
- [Secret Management](features/secrets.md)
- [HashiCorp Vault](features/vault.md)
- [Magic Variables](features/magic.md)

### Security

- [DoS Protection](features/dos-protection.md) - Multi-layered SMTP attack defense
- [DANE & MTA-STS in Robin](security/dane-mta-sts-usage.md) - How Robin enforces security policies
- [TLS Configuration](user/server.md#tls) - Protocols and ciphers
- [SMTP Authentication](user/server.md#authentication) - Auth configuration
- [Vulnerability Disclosure Policy](security/vulnerability-disclosure.md) - How to report a security problem

### Testing

- **[Full Suite Testing](testing/full-suite.md)** - Full suite integration testing
- [Performance Testing](testing/perf-suite.md) - Run and interpret benchmarks
- [SMTP Test Cases](testing/case-smtp.md) - Writing SMTP tests
- [HTTP Assertions](testing/case-http.md) - External validation
- [MIME Building](testing/mime.md) - Dynamic MIME construction in test cases

### Reusable Libraries


**Email & DNS Libraries**

- [DANE Library](lib/dane/readme.md) - TLSA record checking
- [MX Resolution Library](lib/mx/readme.md) - MX resolution with security policies
- [MTA-STS Library](lib/mta-sts/readme.md) - MTA-STS policy handling
- [MIME Library](lib/mime.md) - Email parsing and building
- [IMAP Library](lib/imap.md) - IMAP helper utilities

**Infrastructure Libraries**

- [Dovecot SASL](lib/dovecot-sasl.md) - Dovecot authentication
- [Received Header Parser](lib/received-header.md) - Header analysis
- [Header Wrangler](lib/header-wrangler.md) - Header manipulation
- [HTTP Request Library](lib/request.md) - HTTP client

### Developers

**Architecture & Deployment**

- **[Robin Full Suite](developer/robin-suite.md)** - Complete infrastructure architecture
- [SMTP Flow Diagrams](developer/flowchart.md) - Visual flow charts

**Extending Robin**

- [Plugin Development](developer/plugin-development.md) - Creating plugins
- [Scanner Protocol](features/scanner-protocol.md) - HTTP contract for message scanners

## Common Tasks

Build the [standalone JAR](../readme.md#run-the-standalone-application) first. Run the appropriate command from the repository root. Review the server configuration and replace the sample case path before use.

| Task | Command |
| --- | --- |
| [Start the server](user/server.md) | `java -jar target/robin-jar-with-dependencies.jar --server cfg/` |
| [Run a client case](user/client.md) | `java -jar target/robin-jar-with-dependencies.jar --client --json path/to/test.json5` |
| [Check DANE](lib/dane/readme.md) | `java -jar target/robin-jar-with-dependencies.jar --dane --domain example.com` |
| [Check MTA-STS](lib/mta-sts/readme.md) | `java -jar target/robin-jar-with-dependencies.jar --mtasts --domain example.com` |

## Support

See the [example configuration](../cfg/) for available settings. Report reproducible defects in the project issue tracker.

## Contributing

See the [contribution guide](../contributing.md).
