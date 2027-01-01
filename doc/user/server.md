Server
======
Rudimentary debug server.
It supports user authentication and EHLO / LMTP LHLO scenarios.
Outside configured scenarios everything is accepted.

Configuration
-------------
Server core configuration lives in `server.json5`.
Optional per-message security recording is configured there; see
[Per-message security records](../features/security-record.md).

### TLS

TLS material is validated before listeners start. If STARTTLS or SMTPS is enabled,
an unreadable/invalid keystore or PEM configuration causes startup to fail rather
than continuing without working TLS. To use PEM, configure both `pemCert` (a chain
with the leaf first) and `pemKey` (the matching, unencrypted PKCS8 RSA or EC key).
PEM takes precedence over `keystore`; invalid PEM does not fall back to a keystore.
Expired or not-yet-valid PEM certificates and mismatched keys are rejected.

A renewed certificate needs no restart. Every minute, Robin checks whether the
`pemCert` and `pemKey` files, or the `keystore`, changed. When they did, it loads
them with the same checks, and new connections use them; connections already
encrypted keep the certificate they started with. A change that fails the checks,
such as a certificate written before its key, is logged and the current
certificate kept; the changed files are tried again every minute, so that a key
made readable or a certificate that becomes valid later is loaded without the
files changing again. This suits certbot, acme.sh,
cert-manager, Caddy or any other ACME client that replaces the files in place,
symbolic links included.

STARTTLS is not advertised once TLS is active, and a STARTTLS sent anyway
(after an earlier STARTTLS or on the implicit TLS of the secure port) is refused
with `503 5.5.1 TLS already active` (RFC 3207 4.2).

For outbound certificate validation, `truststore: ""` uses the JVM's configured
or default CA roots. A nonempty `truststore` selects that file and must be readable
with the configured `truststorepassword`. Keep `allowSelfSigned` disabled outside
isolated testing. Both settings also apply to relay, proxy and LMTP servers
configured with `tls: true`, to HTTPS webhooks and to a Stalwart whose `baseUrl` (`stalwart.json5`) is
`https://`, whose certificates must name the
host configured for them. A configuration reload applies both to new connections, as it does a truststore
file that was replaced; a reload that changes none of them keeps the connections that are open.

`tls: true` on a server Robin is configured to send mail to (`relay.json5`, a rule of
`proxy.json5`, `saveLmtp` in `dovecot.json5`) means that mail only goes to it encrypted, by STARTTLS, and to a
verified certificate. If the server does not offer STARTTLS, refuses it or has another
certificate, the connection is given up before any credentials or mail are sent, an error in the log
names the server, and the message is deferred: it stays queued, or its sender is
told to try again, also when the server refuses STARTTLS with a permanent (5xx) reply.
Inline LMTP delivery with `failureBehaviour: "bounce"` bounces it, as it does any failed delivery.
In `relay.json5`, `protocol: "smtp"` greets with HELO, where a server cannot offer
STARTTLS, so with `inboundEnabled` and `tls: true` it is refused when the configuration
is loaded: use `esmtp`. Delivery to the MX hosts of a domain is not affected: there
MTA-STS and DANE decide. If either requires TLS for a host and TLS with it fails, the next host is
tried, and with none left the message stays queued for a retry. If neither does, a host that does not offer
STARTTLS gets the mail in clear text, and one that offers it but refuses it, or fails to negotiate it, is
passed over the same way.

> **Upgrading with `tls: true`:** earlier versions did not check the name in the
> certificate, sent mail in clear text when STARTTLS was not offered, and never used TLS for
> LMTP. Mail to a server that does not pass is now deferred. Before upgrading, check that each such
> server offers STARTTLS and that its certificate
> names the configured host. A server configured by IP address needs that address in its
> certificate (as an IP subject alternative name), or a host name in the configuration instead.
> For a private certificate authority, set `truststore` to a store
> with its certificate; that store replaces the JVM's roots, so it also needs the
> public ones Robin uses. `allowSelfSigned: true` accepts any certificate, for
> every one of these connections, and is for isolated testing only. Mail queued for a relay
> before the upgrade keeps the earlier behaviour when STARTTLS is not offered. So does mail that a
> node of an earlier version sharing the queue database tries and queues again during a rolling
> upgrade, as it drops the requirement: upgrade every node before you rely on it.
> Robin also no longer starts with `inboundEnabled`, `tls: true` and `protocol: "smtp"` in `relay.json5`,
> which sent the mail in clear text: set `protocol: "esmtp"`, or `tls: false` to keep sending in clear text.
> When it loads its configuration, Robin logs one warning for each of these settings that is on, naming the
> servers it applies to: a relay, proxy rules or `saveLmtp` with `tls: true`, and, unless `allowSelfSigned`
> is on, webhooks and a Stalwart reached over `https://`. A warning is logged once, not on every reload.

> **Upgrading with HTTPS webhooks:** earlier versions accepted any certificate from a webhook endpoint. Its
> certificate must now be trusted and name the host in the `url`; see
> [HTTPS Endpoints](../features/webhooks.md#https-endpoints). A call to an endpoint that does not pass fails
> as if the endpoint was down, so a webhook with `waitForResponse: true` and `ignoreErrors: false` then
> answers its command with a temporary error. The response of the RAW webhook no longer changes the reply
> to the client, which has the message accepted by the time it is called.

> **Replies of bots:** the session and email analysis bots reply to the MX hosts of the address replied to,
> without MTA-STS or DANE. Unless `allowSelfSigned` is on, the certificate of such a host must be trusted,
> as before, and must now also name the host: the reply connects to the address of the MX host and checks
> the certificate for its name. A reply to a host that does not pass stays queued for a retry.

> **Client AUTH needs TLS:** a client session with `tls` and `auth`, such as a test case, no longer sends
> its credentials when the server does not offer STARTTLS. The session
> ends with the error `TLS is configured but the server does not offer STARTTLS, so AUTH is not sent`. Set
> `tls: false` for a server that is meant to get them in clear text, or `authBeforeTls: true` in a test
> case that tests this.

> **Upgrading with Stalwart over `https://`:** earlier versions checked its certificate against the JVM's
> CA roots, whatever `truststore` was set to. Before upgrading, check that the `truststore` can be read and holds the
> authority of Stalwart's certificate, or is `""` for the JVM's roots. Otherwise nothing is sent to Stalwart, and
> the mail for it is queued for a retry, or bounced with `inline: true` and `failureBehaviour: "bounce"`.

MAIL FROM Validation
--------------------
Each listener (`smtpConfig`, `secureConfig`, and `submissionConfig`) supports
`skipFromValidation`, defaulting to `false`. Enable it only on listeners that need
to accept sender addresses rejected by JavaMail's additional
`InternetAddress.validate()` check, such as a sender without a domain.
It does not disable MAIL command syntax checks or `InternetAddress` parsing:
missing senders and unparseable addresses still receive `501 5.1.3`.
An explicit null reverse-path (`MAIL FROM:<>`) is accepted with either setting
and preserved as an empty sender when forwarding.

A nonblank JVM system property, `-Dmta.skipfromvalidation=true` or
`-Dmta.skipfromvalidation=false`, takes precedence over every listener's setting.
An absent or whitespace-only property leaves the listener settings unchanged.
Use listener configuration when different ports need different policies.
External applications may set this JVM property from their own settings, but
Robin does not itself synchronize an `MTA.SkipFromValidation` ApplicationSettings
key.

SMTP input framing
------------------
DATA ends only on `<CRLF>.<CRLF>` (RFC 5321 4.1.1.4); the CRLF that ends the
DATA command counts as the first one, so `DATA` followed by `.` is an empty
message. Bare CR and bare LF line endings elsewhere in the message are kept as
data. A line holding only a dot next to a bare CR or LF (such as `<LF>.<LF>`,
`<CR>.<CR>` or `<LF>.<CRLF>`) is refused with `554 5.6.0` and the connection is
closed, because lenient servers end DATA there and it could smuggle a second
message past them. A client that ends DATA with `<LF>.<LF>` must send
`<CRLF>.<CRLF>` instead. A connection that closes before the end of DATA leaves
no message behind. A message that arrived by BDAT is not checked this way, so a
message Robin relays with DATA has such a lone dot doubled, as a dot at a line
start is, and no server on its way ends the message there.

A DATA message refused while it arrives (over `messageSizeLimit`, or not
writable to storage) is read to its end and dropped, then gets its `552` or
`451` reply, and the session goes on, so the sending server bounces or retries
the message rather than seeing a lost connection. A refused BDAT chunk is read
and dropped first too. Input that cannot be read on safely gets its reply and
the connection is closed: the lone dot above, ambiguous header framing, a line
over its limit, a slow transfer, an authenticated submission over its byte
quota, a BDAT chunk not writable to storage or refused by its webhook, a single BDAT chunk larger than
`messageSizeLimit`, or a refused DATA message whose rest is longer than
`messageSizeLimit` (at least 1 MB).
Robin then stops writing and reads and drops what the client still sends, for
up to 5 seconds and 1 MB, so the client gets the reply rather than a reset
connection; nothing read after the reply is taken as a command. A client past
a read deadline gets `421` and is disconnected without waiting.

A message with more than `receivedHeadersLimit` `Received` headers (100 by
default) has most likely been going round between servers, so it is refused with
`554 5.4.6` once it is read, and the session goes on. The sending server then
notifies the sender instead of sending it on another round (RFC 5321 6.3).

Lines are read with fixed bounds, line ending included:

| Input | Limit | Over the limit |
|-------|-------|----------------|
| Command and AUTH response lines | 12288 octets (RFC 4954) | `500 5.5.2 Line too long`, connection closed |
| DATA lines | 65536 octets | `554 5.6.0 Message line too long`, connection closed |
| Replies read from a remote server | 65536 octets and 100 lines | Delivery attempt fails as a temporary error |

Each command is read as one line: a dash after its first three characters does
not join it to the next line. Logged lines are abbreviated to 1024 characters.

SMTP authentication audit
-------------------------
Accepted server-side SMTP AUTH emits an INFO record through
`com.mimecast.robin.audit` after credentials are verified and submission admission
is allowed, before the `235` response is written. SQL, Dovecot SASL, and configured
test users share this path. Each accepted AUTH emits one record; failed,
admission-denied, repeated AUTH on an authenticated connection, anonymous, and
unrelated connections do not emit authentication-success records.

The message portion of the existing Log4j line is:

```text
event=authentication_success protocol=smtp remote_ip=192.0.2.1 username="tony@example.com" auth_method=PLAIN observed_at=2026-12-06T13:36:27.937Z session_uid=01234567-89ab-cdef-0123-456789abcdef
```

`remote_ip` is the literal peer address (IPv4 or IPv6), not reverse DNS.
`observed_at` is the UTC RFC3339 instant of authentication admission, not disconnect.
`auth_method` is the accepted SMTP mechanism (`PLAIN` or `LOGIN`).
SQL uses the existing trimmed, lower-case lookup identity; configured users use
the exact matched name. Dovecot's boolean authentication API does not expose a
canonical returned user, so its record preserves the verified supplied name.
This audit does not change the session's username or authentication behavior.

The username is a double-quoted logfmt string with JSON-compatible escapes for
quotes, backslashes, controls, and line separators. Decode escapes rather than
splitting on spaces; case, Unicode, and special characters are preserved.
Names are capped at 256 Unicode code points without splitting surrogate pairs.
Oversized names append `username_truncated=true`; consumers must not treat that
prefix as a complete identity. Peer address and session UID tokens are capped at
64 characters, and the mechanism at 32. Passwords, AUTH payloads, and tokens are
not included. Restrict access and retention because usernames and IPs identify users.

`connection_outcome` remains a disconnect summary, not a mailbox sign-in event.

Configuration Reload
--------------------
Configuration can be reloaded without restarting the server via the service API.

**Config Viewer UI**: Access the configuration viewer at `http://localhost:8080/config` to:
- View current `properties.json5` and `server.json5` configurations in formatted JSON
- Trigger immediate configuration reload with a button click
- See real-time reload status and error messages

**Reload Endpoint**: Trigger configuration reload via API:

    POST http://localhost:8080/config/reload

This endpoint triggers immediate reload of `properties.json5` and `server.json5` configurations.
The reload operation uses the existing single-threaded scheduler ensuring thread-safe, serialized updates.
Authentication is required if service endpoint authentication is enabled.

**Terminal Examples**:

Using `curl` (no authentication):
```bash
curl -X POST http://localhost:8080/config/reload
```

Using `curl` with authentication:
```bash
curl -X POST http://localhost:8080/config/reload -u username:password
```

Using PowerShell:
```powershell
Invoke-WebRequest -Uri http://localhost:8080/config/reload -Method POST
```

Using PowerShell with authentication:
```powershell
$credentials = Get-Credential
Invoke-WebRequest -Uri http://localhost:8080/config/reload -Method POST -Credential $credentials
```

Success response:
```json
{"status":"OK", "message":"Configuration reloaded successfully"}
```

Error response:
```json
{"status":"ERROR", "message":"Failed to reload configuration: <error details>"}
```

Container health check
----------------------
The Robin image ships its own Docker `HEALTHCHECK`, so compose files and other deployments don't need to define one. The equivalent command is:

```bash
/usr/bin/java -XX:TieredStopAtLevel=1 -XX:+UseSerialGC \
  -Xms8m -Xmx16m -XX:-UsePerfData \
  -cp "/usr/local/robin/robin.jar:/usr/local/robin/lib/*" \
  com.mimecast.robin.Main --health /usr/local/robin/cfg/
```

`--health` reads only `api.port` (default 8090) from `<configDir>/server.json5` (default `/usr/local/robin/cfg/`),
requests `http://127.0.0.1:<port>/health` and exits 0 only on HTTP 200 with status `UP`.
It skips logging, option parsing and secret resolution, so it starts quickly and doesn't need the server's secrets.
See [Health status](../features/endpoints.md#health-status) for what `UP` means.

The image checks every 30 seconds, every 2 seconds during a 60-second start period, with a 5-second timeout and
3 retries. To change the timings, override the `healthcheck` keys in compose without changing `test`:

```yaml
services:
  robin:
    healthcheck:
      interval: 10s
```

Each check starts a separate JVM with a 16 MiB maximum Java heap; native memory adds to its total process memory.
The check inherits the container's
environment, including `JAVA_TOOL_OPTIONS`; flags there, such as a profiling agent or `-XX:StartFlightRecording`,
also run on every check.

The standalone image is based on Amazon Corretto 21 on Amazon Linux 2023 (`amazoncorretto:21-al2023-headless`,
pinned by digest). Use `docker logs` for console output and `docker compose cp <service>:/var/log/robin <dir>` for
log files. The image has a shell for diagnosis; nothing in Robin or the suite depends on it. A weekly workflow
(`.github/workflows/image-scan.yml`) builds the image and fails on a high or critical vulnerability in its system
packages or Java libraries.

The combined benchmark image uses Ubuntu with Java and Dovecot. Its health
check requires both Robin's HTTP health check and a successful `doveadm who`,
so an unavailable mailbox daemon cannot leave that container healthy.

Configuration Store Sync (PostgreSQL)
------------------------------------
If `cfg/config.json5` is enabled, Robin will sync `*.json5` files in the configuration directory from a PostgreSQL-backed JSON store on startup.

- The store is created automatically if it does not exist.
- Robin adds to the store the local `*.json5` files its base does not hold (excluding `config.json5`): all of them while the store is empty, and later any file added to the configuration directory, as by an upgrade. A file the base holds is never replaced from disk; where two nodes add the same file, the first one's copy is kept. A file Robin cannot write, such as one mounted read-only, stays out of the store, as a sync could not replace it; the status names it in `skippedFiles`.
- Only `*.json5` files are synced; non-JSON files (for example, `log4j2.xml`) are not managed by the store.
- Critical files (`server.json5`, `properties.json5`, `client.json5`) are protected from being overwritten by empty (`{}` / `[]`) or invalid payloads.
- The store supports per-instance overrides using `serverId`. Base configuration is read from `server_id = "default"`, and an optional override from `server_id = <serverId>` is merged on top. An empty or missing `serverId` takes the `ROBIN_NODE_ID` environment variable, or `robin1` when that is not set either; `ROBIN_NODE_ID` also names the node in a shared queue.
    - Overrides only replace keys that already exist in the base configuration. Unknown keys in the override are ignored, and logged as a warning naming the server, file and keys. The sync status lists them under `ignoredOverrides`, by file (`{"queue.json5": ["nodeId", "retry.maxAgeSeconds"]}`; `*` for an override that is a list where the base is an object, or the reverse), and names files not used in `skippedFiles`. `POST /config/reload` returns that status as `sync`.
- Each successful sync is recorded in `.robin-config-sync.json` in the configuration directory, with the `jdbcUrl`, `tableName` and `serverId` it came from. A sync whose record cannot be written, as on a full disk, still succeeds, with a warning in the log.
- With `required: true`, Robin never starts on files that did not come from the store. If the sync fails, it starts from the files of the last sync recorded for the same store, so a node restarted while the database is down runs the configuration it had before. With no such record, for example on its first start, it does not start.
    - The status then shows `lastError`, and `lastSuccessEpochMillis` gives the time of the sync the node started from.
- A store that does not answer fails the sync rather than hold startup or a reload: a sync waits up to 5 seconds for a connection and 30 seconds for each statement.

- A reload syncs first. If the configuration is then refused, or the sync fails, the files it replaced are put back, so the next start does not read them while the store is down. The status then shows why in `lastError`. The store keeps what was saved in it: correct it there, as the next sync reads it again.
- A start does the same: if the configuration of the store is refused, Robin logs an error, puts back the files of the sync before and starts with them, with the reason in `lastError`. If there was no sync before, as on a first start, it does not start, and the log says so.
- Until a synced configuration is accepted, the files it replaced are kept in `.robin-config-sync-previous.json` in the configuration directory. If Robin ends before that, the next start puts them back first. Like the files themselves, it may hold secrets.

You can inspect the last sync attempt via:

    GET http://localhost:8080/config/sync/status

External files (auto‑loaded if present in same directory):
- `properties.json5` Global application properties.
- `storage.json5` Email storage options.
- `users.json5` Local test users (disabled when Dovecot auth enabled).
- `scenarios.json5` SMTP behavior scenarios.
- `relay.json5` Automatic relay settings.
- `queue.json5` Persistent relay / retry queue.
- `prometheus.json5` Prometheus remote write metrics settings.
- `dovecot.json5` Socket auth & LDA integration replacing static users.
- `s3.json5` Copy of received messages in an S3 compatible store; see [S3 Storage](../features/s3.md).
- `webhooks.json5` Per-command HTTP callbacks with optional response override.
- `vault.json5` HashiCorp Vault integration settings for secrets management.
- `clamav.json5` ClamAV integration for virus scanning.
- `rspamd.json5` Rspamd integration for spam/phishing detection.
- `scanners.json5` External scanner stages and policies. See [External Scanners](../features/external-scanners.md).
- See [Scan Results](../features/scanners.md) for aggregating and accessing scanner results.
- `blocklist.json5` IP blocklist configuration.
- `blackhole.json5` Blackhole mode configuration.
- `proxy.json5` Proxy mode configuration.
- `bots.json5` Email infrastructure analysis bots configuration. See [Bots](../features/bots.md) for details.

Example `server.json5` (core listeners & feature flags):

    {
      // Hostname to declare in welcome message.
      hostname: "example.com",

      // Interface the server will bind too (default: ::).
      bind: "::",

      // Port the server will listen too (default: 25, 0 to disable).
      smtpPort: 25,

      // Port for secure SMTP via SSL/TLS (default: 465, 0 to disable).
      securePort: 465,

      // Port for mail submission (default: 587, 0 to disable).
      submissionPort: 587,

      // Seconds SMTP sessions open at shutdown have to finish before they are closed (default: 10).
      // Keep the container's stop timeout above this plus queue.shutdownGraceSeconds.
      smtpShutdownGraceSeconds: 10,

      // IPv6 prefix length used to group clients for per-IP DoS limits (default: 128, one address).
      // Large senders run many relays in one /64, so a shorter prefix makes them share one budget.
      // Use 64 against clients rotating addresses, raising maxConnectionsPerIp to suit.
      ipv6PrefixLength: 128,

      // SMTP port configuration
      smtpConfig: {
        // Number of connections to be allowed in the backlog (default: 25).
        backlog: 25,

        // Minimum number of threads in the pool.
        minimumPoolSize: 1,

        // Maximum number of threads in the pool, one per SMTP session (default: 100).
        // Keep it at or above maxTotalConnections and well above maxConnectionsPerIp,
        // so a few client IPs cannot occupy every worker.
        maximumPoolSize: 100,

        // Time (in seconds) to keep idle threads alive.
        threadKeepAliveTime: 60,

        // Maximum number of SMTP transactions to process over a connection.
        transactionsLimit: 305,

        // Maximum number of recipients (emails) allowed per envelope (default: 100).
        recipientsLimit: 100,

        // Maximum number of envelopes (emails) allowed per connection (default: 100).
        envelopeLimit: 100,

        // Maximum number of Received headers a message may arrive with (default: 100, 0 for no limit).
        // A message with more is refused as caught in a mail loop.
        receivedHeadersLimit: 100,

        // Skip additional MAIL FROM validation (default: false); parsing is still enforced.
        skipFromValidation: false,

        // Maximum size of a message in bytes (default: 10242400).
        // Advertised in EHLO as SIZE; a larger MAIL FROM SIZE= is refused with 552 (RFC 1870).
        messageSizeLimit: 10242400, // 10 MB

        // Number of SMTP errors to allow before terminating connection (default: 3).
        // Invalid or unknown commands and failed AUTH count as errors; refused RCPT does not.
        errorLimit: 3

        // DoS limits (dosProtectionEnabled, per-IP and total connections, command rate,
        // data rate, commandTimeoutSeconds, sessionTimeoutSeconds, the shorter
        // stressCommandTimeoutSeconds near the connection or worker limit, tarpitting) are set here too;
        // see doc/features/dos-protection.md.
      },

      // Secure SMTP port configuration
      secureConfig: {
        backlog: 25,
        minimumPoolSize: 1,
        maximumPoolSize: 130, // With maxTotalConnections above smtpConfig's; see doc/features/dos-protection.md.
        threadKeepAliveTime: 60,
        transactionsLimit: 305,
        recipientsLimit: 100,
        envelopeLimit: 100,
        skipFromValidation: false,
        messageSizeLimit: 10242400, // 10 MB
        errorLimit: 3
      },

      // Submission port configuration
      submissionConfig: {
        backlog: 25,
        minimumPoolSize: 1,
        maximumPoolSize: 130, // With maxTotalConnections above smtpConfig's; see doc/features/dos-protection.md.
        threadKeepAliveTime: 60,
        transactionsLimit: 305,
        recipientsLimit: 100,
        envelopeLimit: 100,
        skipFromValidation: false,
        messageSizeLimit: 10242400, // 10 MB
        errorLimit: 3
      },

      // Advertise AUTH support (default: true).
      auth: true,

      // Advertise STARTTLS support (default: true).
      starttls: true,

      // Advertise CHUNKING support (default: true).
      chunking: true,

      // Java keystore (default: /usr/local/keystore.jks).
      keystore: "/usr/local/robin/keystore.jks",

      // Keystore password or path to password file.
      keystorepassword: "avengers",

      // Java truststore (default: /usr/local/truststore.jks).
      truststore: "/usr/local/robin/truststore.jks",

      // Truststore password or path to password file.
      truststorepassword: "avengers",

      // Service endpoint configuration.
      service: {
        // Port for service endpoint.
        port: 8080,
        
        // Authentication type: none, basic, bearer.
        authType: "none",
        
        // Authentication value.
        // For basic: "username:password"
        // For bearer: "token"
        authValue: "",
        
        // IP addresses or CIDR blocks allowed without authentication.
        allowList: []
      },
        
      // API endpoint configuration.
      api: {
        // Port for API endpoint.
        port: 8090,
        
        // Authentication type: none, basic, bearer.
        authType: "none",
        
        // Authentication value.
        // For basic: "username:password"
        // For bearer: "token"
        authValue: "",
        
        // IP addresses or CIDR blocks allowed without authentication.
        allowList: []
      },

      // RBL (Realtime Blackhole List) configuration.
      rbl: {
        // Enable or disable RBL checking (default: false).
        enabled: true,

        // Reject messages from blacklisted IPs (default: false).
        // If false, checks will be made and result saved in session.
        // Handy when using webhooks to decide on rejection.
        rejectEnabled: true,

        // List of RBL providers to check against. IPv4 and IPv6 clients are both checked.
        // An answer that is an error code, such as Spamhaus's 127.255.255.254 for a query through
        // a public DNS resolver, lists nothing: set dns.servers to a local recursive resolver.
        providers: [
          "zen.spamhaus.org",
          "bl.spamcop.net",
          "dnsbl.sorbs.net"
        ],

        // Maximum time in seconds to wait for RBL responses (default: 5).
        timeoutSeconds: 5
      },

      // Chaos headers for testing exception scenarios.
      // WARNING: Do NOT enable in production. This feature allows bypassing normal processing
      // and is intended strictly for development and testing purposes.
      chaosHeaders: false,

      // Enable XCLIENT extension for development and testing only.
      // WARNING: Do NOT enable in production. XCLIENT allows clients to forge sender information
      // and is intended strictly for development and testing purposes.
      xclientEnabled: false,

      // Resolvers and response cache for every DNS lookup Robin makes: MX and address lookups for delivery,
      // MTA-STS, DANE, RBL and DBL, FCrDNS and others.
      // Without servers the system resolver is used. Blocklists such as Spamhaus refuse queries through
      // public resolvers, so list a local recursive resolver when the system one is public.
      // dns: {
      //   // Tried in turn when one fails or times out.
      //   servers: ["127.0.0.1"],
      //   // Per-query timeout (seconds, default: 5), port (default: 53), and TCP for every query (default: false).
      //   timeoutSeconds: 5,
      //   port: 53,
      //   tcp: false,
      //   // Whether answers are cached (default: true). Disable only for debugging.
      //   cacheEnabled: true,
      //   // Most answers the response cache keeps (default: dnsjava's), and the longest a negative
      //   // answer, such as an NXDOMAIN that bounces delivery, is kept (seconds, default: its TTL).
      //   cacheMaxEntries: 0,
      //   cacheMaxNegativeSeconds: 0
      // }
    }

**Service Authentication**: Configure `serviceUsername` and `servicePassword` to enable HTTP Basic Authentication for the service endpoint. 
When both values are non-empty, all endpoints (including `/config` and `/config/reload`) except `/health` will require authentication.
Leave empty to disable authentication.


**API Authentication**: Configure `apiUsername` and `apiPassword` to enable HTTP Basic Authentication for the API endpoint.
When both values are non-empty, all endpoints except `/health` will require authentication.
Leave empty to disable authentication.

Below are concise examples for each auxiliary config file.

`storage.json5` – Local message persistence & cleanup:

    {
      // Enable email storage.
      enabled: true,

      // AutoDelete files at connection/session end.
      // If enabled, files are deleted when the SMTP/IMAP session ends,
      // however queued items are copied and deleted after successful delivery or bounce.
      autoDelete: true,

      // Enable local mailbox storage.
      // If enabled, emails are copied to recipient-specific mailbox folders.
      // If one of the copies cannot be written, none is kept and the sender is asked to try again (451).
      // A recipient no folder can be named after is refused at RCPT (550): one without a domain, as a bare
      // postmaster, or with a part that is no file name. Use postmaster@ your domain instead.
      localMailbox: false,

      // Disable rename by magic header feature.
      disableRenameHeader: true,

      // Path to storage folder.
      path: "/usr/local/robin/store/robin/",

      // Folder for inbound emails. Leave empty to disable. Default: new
      inboundFolder: "new",

      // Folder for outbound emails. Leave empty to disable. Default: .Sent/new
      outboundFolder: ".Sent/new",

      // Auto clean storage on service start.
      clean: false,

      // Auto clean delete matching filenames only.
      patterns: [
        "^([0-9]{8}\\.)"
      ]
    }

### Authentication

`users.json5` – Static test users (ignored if `dovecot.auth` is true):

    {
      // Enable or disable user list for authentication.
      // This feature should be used for testing only.
      // This is disabled by default for security reasons.
      // User list is ignored if Dovecot authentication is enabled.
      listEnabled: false,

      // List of users allowed to authenticate to the server.
      list: [
        {
          name: "tony@example.com",
          pass: "stark"
        }
      ]
    }

### Additional configuration files

`scenarios.json5` – Conditional SMTP verb responses keyed by EHLO/LHLO value:

    {
      // Default scenario to use if no others match.
      "*": {
        rcpt: [
          // Custom response for addresses matching value regex.
          {
            value: "friday\\-[0-9]+@example\\.com",
            response: "252 I think I know this user"
          }
        ]
      },

      // How to reject mail at different commands.
      "reject.com": {
        // Custom response for EHLO.
        ehlo: "501 Not talking to you",

        // Custom response for MAIL.
        mail: "451 I'm not listening to you",

        // Custom response for given recipients.
        rcpt: [
          {
            value: "ultron@reject\\.com",
            response: "501 Heart not found"
          }
        ],

        // Custom response for DATA.
        data: "554 Your data is corrupted"
      },

      // How to configure TLS for failure using a deprecated version and weak cipher.
      "failtls.com" : {
        // Custom response for STARTTLS.
        // STARTTLS also supports a list of protocols and ciphers to use handshake.
        starttls: {
          response: "220 You will fail",
          protocols: ["TLSv1.0"],
          ciphers: ["TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA"]
        }
      }
    }

`relay.json5` – Inbound/outbound relay & LMTP / MX behaviour:

    {
      // Enable inbound relay.
      enabled: false,

      // Enable outbound relay.
      outboundEnabled: true,

      // Enable outbound MX relay.
      // When enabled, the server will perform MX lookups for recipient domains instead of using inbound relay host.
      outboundMxEnabled: true,

      // Disable relay by magic header feature.
      disableRelayHeader: true,

      // Server to forward mail to.
      host: "localhost",

      // Port of SMTP server to forward mail to.
      port: 24,

      // Protocol (Default: ESMTP - Options: SMTP, LMTP, ESMTP, DOVECOT-LDA).
      protocol: "LMTP",

      // Only forward mail over verified TLS, by STARTTLS. Without it the mail is deferred. Not with protocol "SMTP".
      tls: false,

      // Bounce email if relay fails.
      bounce: true
    }

`queue.json5` – Persistence & retry scheduling for failed outbound deliveries:

    {
      // Queue cron initial run delay (in seconds).
      queueInitialDelay: 10,

      // Queue cron processing interval (in seconds).
      queueInterval: 30,

      // Maximum number of messages to attempt to relay per cron tick.
      maxDequeuePerTick: 10,

      // MapDB backend configuration.
      queueMapDB: {
        enabled: true,
        queueFile: "/usr/local/robin/relayQueue.db",
        // Concurrency scale for parallel access.
        // Increase this value to improve performance on high throughput systems.
        // Must be the sum of all listeners max pool sizes (optionally plus 2 for the dequeue cron and queue/list endpoint).
        concurrencyScale: 32
      }
    }

`prometheus.json5` – Remote write metrics push (disabled by default):

    {
      // Enable/disable Prometheus remote write push.
      enabled: false,

      // Your remote write endpoint (Prometheus Agent, VictoriaMetrics, Mimir/Thanos Receive, etc.).
      // Example (Prometheus Agent default): "http://localhost:9201/api/v1/write".
      remoteWriteUrl: "",

      // Push interval and HTTP timeout (seconds).
      intervalSeconds: 15,
      timeoutSeconds: 10,

      // Compress payload with Snappy framed (recommended by most receivers). Set to false to disable.
      compress: true,

      // Include/exclude filters (regex); metric names use '_' instead of '.'.
      include: ["^jvm_.*", "^process_.*", "^system_.*"],
      exclude: [],

      // Static labels added to every series.
      labels: {
        job: "robin",
        instance: "{$hostname}"
      },

      // Optional extra headers to include with the request.
      headers: {},

      // Authentication (choose one)
      bearerToken: "",
      basicAuthUser: "",
      basicAuthPassword: "",

      // Optional multi-tenancy header
      tenantHeaderName: "",
      tenantHeaderValue: ""
    }

`dovecot.json5` – Delegated auth / local delivery agent integration:

    {
      // Enablement.
      auth: false,

      // Path to Dovecot authentication client SASL socket.
      authClientSocket: "/run/dovecot/auth-client",

      // Path to Dovecot user database lookup socket.
      authUserdbSocket: "/run/dovecot/auth-userdb",

      // Save a copy of each email to Dovecot LDA.
      saveToDovecotLda: true,

      // Path to Dovecot LDA binary.
      ldaBinary: "/usr/libexec/dovecot/dovecot-lda",

      // Folder for inbound email delivery via Dovecot LDA.
      // Dovecot handles folder structure internally (e.g., adds "." prefix and "/new" suffix).
      inboxFolder: "INBOX",

      // Folder for outbound email delivery via Dovecot LDA.
      // Dovecot handles folder structure internally (e.g., adds "." prefix and "/new" suffix).
      sentFolder: "Sent"
    }

`webhooks.json5` – Optional HTTP hooks per SMTP extension (showing one example only):

    {
      // EHLO/HELO/LHLO - Initial connection command.
      "ehlo": {
        // Enable webhook for this extension.
        enabled: false,

        // Webhook endpoint URL.
        url: "http://localhost:8000/webhooks/ehlo",

        // HTTP method (GET, POST, PUT, PATCH, DELETE).
        method: "POST",

        // Timeout in milliseconds.
        timeout: 5000,

        // Wait for webhook response before processing extension.
        waitForResponse: true,

        // Ignore errors and continue processing if webhook fails.
        ignoreErrors: false,

        // Authentication type: none, basic, bearer.
        authType: "none",

        // Authentication value (username:password for basic, token for bearer).
        authValue: "",

        // Include session data in payload.
        includeSession: true,

        // Include envelope data in payload.
        includeEnvelope: true,

        // Include verb data in payload.
        includeVerb: true,

        // Custom HTTP headers.
        headers: {
          "X-Custom-Header": "value"
        }
      }
    } /* other verbs: starttls, auth, rcpt, data, bdat, mail, rset, raw, help, quit, lhlo */

`vault.json5` – HashiCorp Vault integration for secrets management:

    {
      // Enable or disable Vault integration (default: false).
      enabled: false,

      // Vault server address (e.g., "https://vault.example.com:8200").
      address: "https://vault.example.com:8200",

      // Vault authentication token or path to token file.
      token: "",

      // Vault namespace (optional, for Vault Enterprise).
      namespace: "",

      // Skip TLS certificate verification (use only in development).
      skipTlsVerification: false,

      // Connection timeout in seconds (default: 30).
      connectTimeout: 30,

      // Read timeout in seconds (default: 30).
      readTimeout: 30,

      // Write timeout in seconds (default: 30).
      writeTimeout: 30
    }

`clamav.json5` – ClamAV integration for virus scanning:

    {
      // ClamAV server settings
      clamav: {

        // Enable/disable ClamAV scanning.
        enabled: false,

        // Scan email attachments individually for better results.
        scanAttachments: false,

        // Total time in seconds allowed for scanning one message's attachments, counted from the
        // end of the whole-message scan. When exceeded, the onFailure action applies.
        scanAttachmentsTimeout: 120,

        // ClamAV server host.
        host: "localhost",

        // ClamAV server port.
        port: 3310,

        // Connection timeout in seconds.
        timeout: 5,

        // Action to take when a virus is found.
        // "reject" - Reject the email with a 5xx error.
        // "discard" - Accept the email and discard it.
        // "tag" - Accept the email and add an X-Scanner-ClamAV header.
        onVirus: "reject",

        // Action when ClamAV is unavailable: "continue", "defer" or "reject".
        onFailure: "defer"
      }
    }

`blocklist.json5` – IP blocklist configuration:

    {
      // Enable IP blocklist checking.
      enabled: false,

      // List of IP addresses or CIDR ranges to block.
      // Entries must be IP addresses or CIDR blocks; any other, as a host name, stops startup and a reload when enabled.
      entries: [
        "192.168.1.0/24",
        "10.0.0.5"
      ]
    }

`whitelist.json5` uses the same `enabled` and `entries` keys for trusted clients
that bypass the connection and command rate limits and RBL checks; the time limits
still apply to them (see [dos-protection.md](../features/dos-protection.md)). Both lists are parsed once per
configuration load, so matching never resolves host names on the accept thread.
An enabled list with an entry that is not an IP address or CIDR block stops
startup and a reload with an error naming the entry, as it would match no
client: write `192.168.1.1`, `10.0.0.0/24` and `2001:db8::1`, not
`192.168.001.001`, `10.0.0/24` or `[2001:db8::1]`.

`blackhole.json5` – Blackhole mode configuration:

    {
      // Enable blackhole mode.
      // In this mode, the server accepts all mail but discards it.
      enabled: false,

      // Log discarded messages.
      logDiscarded: true,

      // Response to give clients (appears as success to the client).
      response: "250 Message accepted and will be processed"
    }


`proxy.json5` – Proxy mode configuration:

    {
      // Enable proxy mode.
      enabled: false,

      // List of proxy rules.
      // Only the FIRST matching rule will proxy the email.
      // Connections are REUSED across multiple envelopes for performance.
      rules: [
        {
          // Matching patterns (regex)
          rcpt: ".*@proxy-destination\\.example\\.com",

          // Proxy destination (hosts is an array for failover support)
          hosts: ["relay.example.com", "backup-relay.example.com"],
          port: 25,
          protocol: "esmtp",  // smtp, esmtp, or lmtp
          tls: false,  // Only send over verified TLS, by STARTTLS

          // Direction filtering (optional, default: both)
          direction: "both",  // both, inbound, or outbound

          // Authentication (optional)
          authUsername: "user",
          authPassword: "pass",
          authMechanism: "PLAIN",

          // Action for non-matching recipients
          action: "none"  // accept, reject, or none
        }
      ]
    }

See [Proxy Documentation](../features/proxy.md) for detailed configuration and examples.

Behind a load balancer
----------------------

A TCP load balancer in front of Robin hides the client's address: every connection
seems to come from the balancer. Robin reads the address from the PROXY protocol
header, version 1 or 2, that HAProxy (`send-proxy` or `send-proxy-v2`), nginx
(`proxy_protocol on`), Envoy, Traefik and cloud network load balancers can send.

List the balancers in each listener's configuration (`smtpConfig`, `secureConfig`,
`submissionConfig`):

    smtpConfig: {
      proxyProtocolTrusted: ["10.0.0.0/24", "2001:db8:10::/64"]
    }

Entries are IP addresses and CIDR blocks, read once when the listener starts. A host
name, or anything else that is not one, stops the node from starting, and a reload
that sets one keeps the configuration it replaces.

- Connections from a listed address must start with the header within 10 seconds,
  or are closed. On the secure port, the header comes before the TLS handshake.
- Blocklists, the whitelist, GeoIP, connection limits, RBL checks, SPF and the
  `Received` header all use the client's address from the header.
- An IPv4 client that a dual-stack balancer sends as an IPv4-mapped IPv6 address,
  such as `::ffff:203.0.113.7`, is taken as its IPv4 address, `203.0.113.7`.
- A balancer's own connections, such as health checks, may send `PROXY UNKNOWN`
  or a version 2 `LOCAL` header; Robin then uses the balancer's address, and does
  not hold them to the connection limits, which frequent health checks would pass.
- Connections from addresses that are not listed are served as direct clients,
  so a listener can take both.

List only the balancers. Anyone who can connect from a listed address can claim
to be any client and get past every check made by address.

XCLIENT Extension
-----------------

The XCLIENT extension allows SMTP clients to override connection attributes such as the client hostname, IP address, and HELO/EHLO name. This is primarily used by mail proxies and filters that want to preserve the original client information when forwarding mail to another MTA.

**WARNING:** This feature is intended for development and testing purposes only. Do NOT enable in production environments as XCLIENT allows clients to forge sender information, which can be a significant security risk if exposed without proper access controls.

### Configuration

Enable XCLIENT in `server.json5`:

    {
      // Enable XCLIENT extension for development and testing only.
      // WARNING: Do NOT enable in production.
      xclientEnabled: true
    }

### Security Considerations

- XCLIENT should **only** be enabled in controlled development/testing environments
- Never enable XCLIENT on production mail servers accessible from the internet
- If you must use XCLIENT in production, implement strict IP-based access controls
- Consider using proxy mode or relay configurations as safer alternatives

### Usage

When enabled, clients can use the XCLIENT command to override connection attributes:

    XCLIENT NAME=mail.example.com ADDR=192.0.2.1 HELO=client.example.com

See the [Postfix XCLIENT documentation](http://www.postfix.org/XCLIENT_README.html) for the complete protocol specification.

Chaos Headers
-------------

The chaos headers feature allows testing exception scenarios by forcing storage processors to return predefined results.

**WARNING:** This feature is intended for testing purposes only. Do NOT enable in production environments as it allows forcing specific return values without normal validation.

### Configuration

Enable chaos headers in `server.json5`:

    {
      // Chaos headers for testing exception scenarios.
      // WARNING: Do NOT enable in production.
      chaosHeaders: true
    }

### Usage

Add `X-Robin-Chaos` headers to test emails with the format:

    X-Robin-Chaos: ClassName; param1=value1; param2=value2

Where:
- `ClassName` - The implementation class where the action occurs.
- Parameters define the forced behavior.

Multiple chaos headers can be present in the same email to test different scenarios.

### Examples

**Force any storage processor to return a specific value:**

    X-Robin-Chaos: LocalStorageClient; processor=AVStorageProcessor; return=true
    X-Robin-Chaos: LocalStorageClient; processor=SpamStorageProcessor; return=false
    X-Robin-Chaos: LocalStorageClient; processor=LocalStorageProcessor; return=true

This forces the specified storage processor to return the predefined value without performing its normal processing logic. The `processor` parameter should match the processor class name (e.g., `AVStorageProcessor`, `SpamStorageProcessor`, `LocalStorageProcessor`, `DovecotStorageProcessor`). The `return` parameter specifies the forced return value (`true` to continue, `false` to fail).

**Important:** The processor is still called and can perform initialization or logging, but it returns the forced value immediately before executing its main logic.

**Simulate Dovecot LDA storage failure:**

    X-Robin-Chaos: DovecotLdaClient; recipient=tony@example.com; exitCode=1; message="storage full"

This simulates a storage failure for the specified recipient with exit code `1` and error message `storage full`.

**Simulate Dovecot LMTP delivery failure for one recipient:**

    X-Robin-Chaos: DovecotLmtp; recipient=happy@example.com

The named recipient is removed from inline LMTP delivery and sent through `failureBehaviour` (retry queue or bounce), while the other recipients are delivered normally. The client still receives 250. Queued retries are delivered over LMTP without the chaos check, so the message arrives once the queue retries it. The `recipient` parameter is required.

**Simulate a relay queue, scanner or DKIM signer that fails:**

    X-Robin-Chaos: PersistentQueue
    X-Robin-Chaos: ClamAVClient
    X-Robin-Chaos: RspamdClient
    X-Robin-Chaos: DkimSigner; domain=example.com

The queue refuses the message's relay sessions; the scan fails before the scanner is called, and its `onFailure` applies; Robin's DKIM signer fails for the domain. Each refuses the message with a temporary failure by default.

**Test multiple scenarios:**

    X-Robin-Chaos: LocalStorageClient; processor=AVStorageProcessor; return=true
    X-Robin-Chaos: DovecotLdaClient; recipient=user1@example.com; exitCode=0; message="success"
    X-Robin-Chaos: DovecotLdaClient; recipient=user2@example.com; exitCode=1; message="quota exceeded"

See [magic.md](../features/magic.md) for complete chaos headers documentation.

Mailbox Delivery Backends
------------------------
Robin supports two mailbox delivery backends for saving emails:
- **LDA (Local Delivery Agent):** Requires Robin and Dovecot in the same container, uses UNIX socket and binary. Recommended for local setups.
- **LMTP (Local Mail Transfer Protocol):** Default backend, uses a configurable LMTP server list, works with SQL auth and does not require Robin and Dovecot in the same container. Recommended for distributed and SQL-backed setups.

Backend selection is automatic: the system checks which backend is enabled (`saveLda.enabled` or `saveLmtp.enabled`). LMTP takes precedence if both are enabled. Backend-specific options are grouped under `saveLda` and `saveLmtp` config objects. Shared options (inline save, failure behaviour, max retry count) are top-level.

Example dovecot.json5 configuration:
```json5
{
  saveLmtp: {
    enabled: true,
    servers: ["127.0.0.1"],
    port: 24,
    tls: false // Only deliver over verified TLS, by STARTTLS.
  },
  saveLda: {
    enabled: false,
    ldaBinary: "/usr/libexec/dovecot/dovecot-lda",
    inboxFolder: "INBOX",
    sentFolder: "Sent"
  },
  inlineSaveMaxAttempts: 2,
  inlineSaveRetryDelay: 3,
  failureBehaviour: "retry"
}
```

Operational Requirements
-----------------------
- **LDA backend:** Robin and Dovecot must run in the same container or host, with access to the UNIX socket and LDA binary.
- **LMTP backend:** Robin can deliver to any LMTP server in the configured list, trying them in order until one accepts the connection, within 30 seconds for all of them together, and trying one that did not accept last for a minute, does not require local Dovecot, and is recommended for SQL-backed and distributed setups.
