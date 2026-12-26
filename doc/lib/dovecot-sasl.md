Dovecot SASL & User Lookup Integration
=====================================

Overview
--------
Robin integrates with Dovecot using two separate UNIX domain sockets:
- Authentication (SASL): `DovecotSaslAuthNative` -> `/run/dovecot/auth-client`
- User existence lookup: `DovecotUserLookupNative` -> `/run/dovecot/auth-userdb`

The separation allows lightweight recipient validation (RCPT) without exposing passwords while keeping full SASL AUTH logic independent.

Mailbox Delivery Backends
-------------------------
Robin supports two mailbox delivery backends:
- **LDA (Local Delivery Agent):** Requires Robin and Dovecot in the same container, uses UNIX socket and binary. Recommended for local setups.
- **LMTP (Local Mail Transfer Protocol):** Default backend, uses a configurable LMTP server list, works with SQL auth and does not require Robin and Dovecot in the same container. Recommended for distributed and SQL-backed setups.

Backend selection is automatic: the system checks which backend is enabled (`saveLda.enabled` or `saveLmtp.enabled`). LMTP takes precedence if both are enabled. Backend-specific options are grouped under `saveLda` and `saveLmtp` config objects. Shared options (inline save, failure behaviour, max retry count) are top-level.

Requirements
------------
- Java 21+ (UNIX domain sockets)
- Running Dovecot with `auth-client` and `auth-userdb` listeners
- Proper filesystem permissions on the sockets
- For LMTP, a reachable LMTP server (default: localhost:24)

Configuration (`dovecot.json5`)
-------------------------------
```json5
{
  auth: true,
  authSocket: {
    enabled: false,
    client: "/run/dovecot/auth-client",
    userdb: "/run/dovecot/auth-userdb"
  },
  authSql: {
    enabled: true,
    jdbcUrl: "jdbc:postgresql://robin-postgres:5432/robin",
    user: "robin",
    password: "robin",
    passwordQuery: "SELECT password FROM users WHERE email = ?",
    userQuery: "SELECT home, uid, gid, maildir AS mail FROM users WHERE email = ?"
  },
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
  // Shared mailbox delivery options for both backends.
  inlineSaveMaxAttempts: 2,
  inlineSaveRetryDelay: 3,
  failureBehaviour: "retry"
}
```

Note: The `authSocket` and `authSql` objects now use an `enabled` flag for backend selection. The legacy `authBackend` key is deprecated and should not be used. Only one authentication backend should be enabled at a time for clarity and security.

Operational Requirements
-----------------------
- **LDA backend:** Robin and Dovecot must run in the same container or host, with access to the UNIX socket and LDA binary.
- **LMTP backend:** Robin can deliver to any LMTP server in the configured list, trying them in order until one accepts the connection, within 30 seconds for all of them together, and trying one that did not accept last for a minute, does not require local Dovecot, and is recommended for SQL-backed and distributed setups.

User Lookup Example
-------------------
```java
import com.mimecast.robin.sasl.DovecotUserLookupNative;
import java.nio.file.Paths;

try (DovecotUserLookupNative lookup = new DovecotUserLookupNative(Paths.get("/run/dovecot/auth-userdb"))) {
    if (lookup.validate("user@example.com", "smtp")) {
        System.out.println("User exists");
    } else {
        System.out.println("Unknown user");
    }
}
```

If you want to read the socket from runtime config, use the typed config API:
```java
Path userdb = Paths.get(com.mimecast.robin.main.Config.getServer().getDovecot().getAuthSocket().getUserdb());
try (DovecotUserLookupNative lookup = new DovecotUserLookupNative(userdb)) { ... }
```

Authentication Examples
-----------------------

### Managed recipient routing

Enable `recipientRouting.enabled` in `server.json5` only after installing the
shared `users`, `aliases`, and `mail_domains` schema and enabling a local mailbox
backend. It defaults to false, preserving legacy test/userdb routing.

```json5
recipientRouting: {
  enabled: true,
  allowExternalForwarding: false,
  maxDepth: 10,
  maxRecipients: 100
}
```

The directory reads all `aliases.destination` rows for an exact lowercased source;
legacy alias query overrides and `LIMIT 1` do not govern managed routing.
`mail_domains(domain,enabled,plus_addressing,catch_all)` is authoritative:
disabled domains are denied even as forwarding targets. Missing domains are
external, never implicitly hosted. Direct external submission recipients require
AUTH; inbound external roots are denied.

Aliases override implicit mailbox delivery. To retain a local copy while
forwarding, add an explicit self-edge plus other destination rows. The self-edge
terminates only when that exact enabled local mailbox exists. Nested aliases and
groups expand all branches with deduplication. Exact aliases and users precede
plus stripping, which requires `plus_addressing=true`; catch-all applies only when
explicitly declared. Unknown recipients, malformed targets and cycles reject the
whole RCPT expansion without modifying earlier accepted recipients. Expansion
limits return `452`, policy/unknown-recipient failures `550`, and SQL outages `451`.

External alias or catch-all destinations require `allowExternalForwarding=true`
and enabled MX relay/queue processing. The default false intentionally blocks
external forwarding in managed mode even if existing Admin alias rows were saved
successfully. Saved CRUD is not evidence of active delivery. `maxDepth` must be
1-100 and `maxRecipients` 1-100000; the listener recipient limit also applies.

Final local targets go only to mailbox delivery; external targets go only to
durable MX jobs, including explicitly permitted inbound forwards. Managed inline
mailbox delivery uses a separate transport session and preserves the original
receipt envelopes, forward targets and message-source references. Local LDA
targets use Inbox delivery regardless of whether the message originated on a
submission listener; legacy testing/Sent-folder behavior is unchanged with
managed routing disabled. Routing rows never imply sender grants or shared
mailbox ACLs. Forwarding preserves the original reverse path; SRS/ARC rewriting
and list subscription/moderation are not provided by this directory feature.

### Production submission identity policy

Set `requireAuthentication: true` in both `secureConfig` (465) and
`submissionConfig` (587) in `server.json5`. This makes implicit-TLS submission
require AUTH before MAIL as well as STARTTLS submission. The listener option
defaults to false to preserve testing scenarios. AUTH PLAIN supports both the
inline initial response and the challenge form; an authenticated connection
cannot change principal by issuing another AUTH command.

Enable the independent `senderAuthorization: {enabled: true}` root setting to
require explicit sender grants in the shared SQL authentication database.
`mail_sender_grants(account,address,grant_type)` contains exact lowercased
authenticated principals and permitted sender addresses. Supported grant types
are `primary`, `alias`, and `delegated`; routing aliases do not confer send
permission. Even an account's primary address needs an explicit grant.

The default query joins the grant to the current `users.email` account and an
enabled `mail_domains.domain`, preventing orphan grants and disabled-domain
submission. `senderAuthorization.query` may override that query and receives
exact lowercased account and sender parameters, in that order. Query execution
has a five-second timeout.

The envelope sender must be granted before MAIL succeeds. Before accepting
DATA or BDAT LAST, Robin requires one unambiguous From mailbox and authorizes
it independently; an optional Sender mailbox must also be granted. A grant
denial or malformed/ambiguous author returns `550 5.7.1`; an unavailable
authorization store returns `451 4.7.0`, never permission. Authenticated
submission with a null reverse path is not implicitly permitted. Unauthenticated
Internet delivery and its null-sender DSNs are unaffected by this opt-in policy.

Independently of sender-grant enablement, raw header framing is checked before
authorization, scanning, or signing. DATA and BDAT reject standalone header CR
and prohibited ASCII header controls with `554 5.6.0`; early receipt failures
close the connection so unread content cannot be interpreted as commands.
LF/CRLF headers, folding TAB, and UTF-8 bytes remain supported. Body CR bytes
are outside this header check; existing DATA transport conventions are unchanged.
Message bytes are checked, not silently repaired for signature
verification. This does not impose a new total-header-size limit.

Custom `StorageClient` implementations should override `abort()` to discard
their owned temporary receipt data after rejection; its default closes the
receipt stream. The local storage implementation discards unaccepted spill
files and independently validates the materialized source before processors,
including paths that do not otherwise need a MIME parse.

PLAIN (single step):
```java
import com.mimecast.robin.sasl.DovecotSaslAuthNative;
import java.nio.file.Paths;
try (DovecotSaslAuthNative auth = new DovecotSaslAuthNative(Paths.get("/run/dovecot/auth-client"))) {
    boolean ok = auth.authenticate("PLAIN", true, "user@example.com", "secret", "smtp", "127.0.0.1", "203.0.113.5");
    System.out.println(ok ? "Auth success" : "Auth failed");
}
```

Using runtime-config socket path:
```java
Path client = Paths.get(com.mimecast.robin.main.Config.getServer().getDovecot().getAuthSocket().getClient());
try (DovecotSaslAuthNative auth = new DovecotSaslAuthNative(client)) { ... }
```

Complete Flow
-------------
```java
import com.mimecast.robin.sasl.*;
import java.nio.file.Paths;

// 1. Validate recipient/user exists (RCPT stage)
Path userdb = Paths.get(com.mimecast.robin.main.Config.getServer().getDovecot().getAuthSocket().getUserdb());
try (DovecotUserLookupNative lookup = new DovecotUserLookupNative(userdb)) {
    if (!lookup.validate("user@example.com", "smtp")) {
        System.out.println("Unknown user");
        return;
    }
}
// 2. Authenticate (AUTH stage)
Path client = Paths.get(com.mimecast.robin.main.Config.getServer().getDovecot().getAuthSocket().getClient());
try (DovecotSaslAuthNative auth = new DovecotSaslAuthNative(client)) {
    if (auth.authenticate("PLAIN", true, "user@example.com", "userPassword", "smtp", "192.168.1.10", "203.0.113.50")) {
        System.out.println("Authentication successful");
    } else {
        System.out.println("Authentication failed");
    }
}
```

SQL-based Auth & User Lookup (Robin)
------------------------------------

Robin supports using an SQL backend as an alternative to Dovecot UNIX domain sockets for
both user existence lookups (RCPT) and authentication (AUTH). This is controlled via
`cfg/dovecot.json5` using the `authSql.enabled` flag.

When SQL authentication is enabled, Robin validates the password query and,
when user lookup is enabled, the user/domain/alias queries before starting queue
workers or mail listeners. A blank password query selects the existing default
pgcrypto query; enabled user lookup requires a non-empty `userQuery`.
A query the database refuses, such as one naming a missing table, stops startup
rather than leaving the authentication providers uninitialized. A database that
does not answer does not: the node starts without checking the queries, so a
database outage does not keep restarting every node, and answers as below until
the database answers. A database that refuses the authSql user or password is
logged as an error naming the credentials, at startup and at most once a minute
while AUTH meets it, as the node will not recover until they are fixed. Empty
optional domain/alias queries retain their documented skip behavior.

At runtime, SQL authentication failures produce `454 4.7.0` and directory
failures `451` temporary SMTP responses so clients can retry. A reachable database returning invalid
credentials still produces `535`; a genuinely unknown recipient/domain still
produces `550`. Programmatic `SqlAuthProvider` and `SqlUserLookup` calls throw
`IllegalStateException` with the SQL failure as their cause instead of returning
false or an empty result for an outage.

Two settings bound how long a lookup waits during an outage, so the `451` comes
quickly instead of holding the SMTP session:

- `connectionTimeoutMillis` (default 5000, 250 to 60000): how long to wait for a
  pooled connection.
- `socketTimeoutSeconds` (default 60, 0 to 600, 0 leaves the driver's default):
  how long a query waits for the database to answer. Set for PostgreSQL, MariaDB
  and MySQL URLs; other drivers keep their default.

A value out of bounds stops startup with an error, and a reload keeps the running
configuration, rather than failing every lookup once Robin runs.

`maxPoolSize` (default 8, 1 to 64) caps the connections lookups, SMTP
authentication, sender authorization and the users API hold to this database at
once. Size it with the other pools of every node in mind (see the queue's
`maxPoolSize`), since each node opens its own.

### Domain, Alias, and Mailbox Lookups

The SQL backend supports three query types that replicate Postfix virtual domain behavior:

- **domainQuery** — Checks if a domain is served by this mail system. Called at RCPT TO before user lookup. If empty, the check is skipped (all domains accepted).
- **aliasQuery** — Resolves aliases to real destination addresses. Called at RCPT TO and before LMTP/LDA delivery. If empty, alias resolution is skipped.
- **userQuery** — Checks if a specific user/mailbox exists (existing behavior).

Configuration example (`cfg/dovecot.json5`):
```json5
{
  authSql: {
    enabled: true,
    jdbcUrl: "jdbc:postgresql://robin-postgres:5432/robin",
    user: "robin",
    password: "robin",
    passwordQuery: "SELECT password FROM users WHERE email = ?",
    userQuery: "SELECT home, uid, gid, maildir AS mail FROM users WHERE email = ?",
    domainQuery: "SELECT 1 FROM users WHERE email LIKE '%@' || ? UNION SELECT 1 FROM aliases WHERE source LIKE '%@' || ? UNION SELECT 1 FROM auto_aliases WHERE source LIKE '%@' || ?",
    aliasQuery: "SELECT destination FROM (SELECT destination, 0 as priority FROM aliases WHERE source = ? AND destination <> '' UNION SELECT email as destination, 1 as priority FROM users WHERE email = ? UNION SELECT destination, 2 as priority FROM auto_aliases WHERE source = ? AND destination <> '') AS t ORDER BY priority LIMIT 1"
  }
}
```

**Query parameter binding:**
- `domainQuery`: All `?` parameters receive just the domain (e.g., `example.com`). The SQL handles the `'%@' ||` prefix.
- `aliasQuery`: All `?` parameters receive the full email address.
- `userQuery`: Single `?` parameter receives the full email address.

### RCPT TO Flow (with SQL backend)

1. Extract domain from recipient address.
2. `isDomainServed(domain)` — reject with 550 5.1.2 if domain not served.
3. `resolveAlias(email)` — if alias resolves, use resolved address for user lookup.
4. `lookup(resolvedEmail)` — reject with 550 5.1.1 if user not found.

### Delivery Flow (LMTP/LDA)

Before delivery, aliases are resolved again so the email is delivered to the correct mailbox.
This ensures that even if the RCPT TO accepted the alias address, delivery uses the real mailbox.

When SQL user lookup is enabled, LMTP delivery is limited to recipients that resolve to a local
mailbox user. External recipients of outbound messages are relayed and never offered to the
mailbox server, so servers that create mailboxes on first delivery only create them for real users.
A message to both keeps both: the local recipients go to the mailbox server and the others to the relay.
An alias and its real address in one message are one mailbox, which gets one copy, and so are
addresses that differ in case only. For external recipients only the case of the domain is ignored.
If the lookup itself fails, a submitted message is refused with a temporary error, as delivering and relaying it
could send it twice. The recipients of an incoming message are kept and the mailbox server decides.

Each recipient is handled once: delivered, queued for another attempt, or relayed. The same holds for Stalwart. An
alias of an external address is relayed to that address. A bot address is only given to its bot, never
to the mailbox server or a relay. Inbound relaying, when enabled, gets every recipient that is not a bot, with aliases resolved.
Stalwart is not offered submitted mail without managed routing; all of it is relayed. Its aliases are resolved
first all the same, so while that lookup fails a submitted message is refused with a temporary error here too.
With both Dovecot and Stalwart enabled, aliases are resolved once and both get the same recipients.

A failure notice goes to the sender of the message that failed, also when one session
sends several. A message without a sender gets none.

Without SQL user lookup Robin cannot tell local recipients from external ones, so with outbound relaying
every recipient is both offered to the mailbox server and relayed.

### Mail Proxy Authentication

Mailbox servers that cannot resolve aliases themselves (for example Cyrus IMAP) can be fronted by an
nginx mail proxy that asks Robin to authenticate each IMAP/POP3 login over `auth_http`. Robin resolves the
login the same way the bundled Dovecot passdb does: an exact user first, then an alias or auto alias whose
destination is an existing user. The password is checked against that user and nginx is told to log in to
the backend as the canonical address, so every address lands in the same mailbox.

Enable it in cfg/dovecot.json5:
```json5
{
  proxyAuth: {
    enabled: true,
    imap: "imap-store:143",
    pop3: ""
  }
}
```

nginx side:
```nginx
mail {
    auth_http http://robin:8090/mail/proxy-auth;
    proxy_pass_error_message on;

    server {
        listen 993 ssl;
        protocol imap;
        # ssl_certificate / ssl_certificate_key ...
    }
}
```

See [Endpoints](../features/endpoints.md) for the request and response headers, and
[Suite mailbox backends](../developer/suite-mailbox-backends.md) for the bundled Cyrus IMAP setup.
Java usage examples
-------------------

SqlUserLookup (RCPT / userdb lookup):
```java
import com.mimecast.robin.sasl.SqlUserLookup;
SqlUserLookup lookup = new SqlUserLookup("jdbc:postgresql://robin-postgres:5432/robin", "robin", "robin", "SELECT home, uid, gid, maildir AS mail FROM users WHERE email = ?");
Optional<SqlUserLookup.UserRecord> r = lookup.lookup("tony@example.com");
if (r.isPresent()) System.out.println("Found: " + r.get().email);
lookup.close();
```

SqlAuthProvider (AUTH):
```java
import com.mimecast.robin.sasl.SqlAuthProvider;
SqlAuthProvider auth = new SqlAuthProvider("jdbc:postgresql://robin-postgres:5432/robin", "robin", "robin", null);
boolean ok = auth.authenticate("tony@example.com", "stark");
System.out.println(ok ? "Auth OK" : "Auth Failed");
auth.close();
```

PEM Certificate Support
-----------------------

Robin supports PEM certificates as an alternative to JKS keystores for TLS. If both `pemCert` and
`pemKey` are configured in `server.json5`, they take precedence over the JKS `keystore` setting.

Configuration (`server.json5`):
```json5
{
  pemCert: "/etc/letsencrypt/live/example.com/fullchain.pem",
  pemKey: "/etc/letsencrypt/live/example.com/privkey.pem",
  keystorepassword: "avengers"
}
```

- Supports both RSA and EC private keys (PKCS8 PEM format).
- The certificate file may contain a full chain (e.g., Let's Encrypt `fullchain.pem`).
- The `keystorepassword` is used for the internally generated PKCS12 keystore.
- Works with both STARTTLS (port 587) and SMTPS (port 465).

Notes
-----
- SqlAuthProvider uses Postgres' `crypt()` function (pgcrypto) to verify passwords server-side.
- Ensure `pgcrypto` extension is installed and Postgres image is glibc-backed (e.g., `postgres:15`) for SHA512-CRYPT support.
- SQL backend provides a consolidated storage model and simplifies environments where Dovecot is not used.
