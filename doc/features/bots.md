# Email Infrastructure Analysis Bots

## Overview

Robin supports automated email infrastructure analysis bots that can receive emails and automatically reply with diagnostic information about the email and sending infrastructure. This feature is useful for:

- Analyzing email headers and authentication
- Checking DNS records (SPF, DKIM, DMARC)
- Reviewing TLS/SMTP connection details
- Identifying missing or misconfigured infrastructure elements
- Detecting spam and virus scanning results

## How It Works

Report attachment selection shares the MIME library's supplied-filename decoding.
DMARC and TLS report bots recognize ordinary filename/name parameters and
single-segment RFC 2231 extended values, including Unicode filenames. Disposition
filenames take precedence over Content-Type names, and plain parameters take
precedence over extended values. Numbered parameter continuations are not supported.

Forensic reports retain enclosed message containers as well as their flattened
parts. The first original-header source supplies the original header block and
Subject; the enclosed body and later nested messages do not overwrite that header
source. File-backed parts remain available throughout shared bot processing and
are released when the shared parser closes.

When an email is sent to a configured bot address:

1. **Detection**: The `ServerRcpt` processor checks if the recipient matches any bot address patterns
2. **Recording**: Matched bot addresses are recorded in the `MessageEnvelope` with their associated bot names
3. **Processing**: After email storage, each matched bot is processed in a separate thread to avoid blocking the SMTP connection
4. **Analysis**: The bot analyzes the email, session data, and infrastructure
5. **Response**: The bot generates a response email with analysis results and queues it for delivery

## Configuration

### Bot Configuration File

Create a `bots.json5` file in your configuration directory:

```json5
{
  // List of bot definitions
  bots: [
    {
      // Regex pattern to match bot addresses
      // Supports sieve addressing: robot+token@example.com
      addressPattern: "^robotSession(\\+[^@]+)?@example\\.com$",

      // List of IP addresses or CIDR blocks allowed to trigger this bot
      // This prevents abuse by restricting who can use the bot
      // Empty list means all IPs are allowed (not recommended for production)
      allowedIps: [
        "127.0.0.1",
        "::1",
        "192.168.1.0/24",
        "10.0.0.0/8"
      ],

      // List of allowed tokens for authentication (alternative to IP restrictions)
      // Tokens are extracted from addresses like: robot+token@example.com
      // Empty list means no token validation (not recommended for production)
      allowedTokens: [
        "secret123",
        "token456"
      ],

      // Name of the bot implementation to use from the factory
      // Currently supported: "session", "email"
      botName: "session",

      // Default reply-address source for the session/email bots: false (default)
      // prefers header addresses (Reply-To/From) then falls back to envelope
      // MAIL FROM; true prefers envelope MAIL FROM then falls back to headers.
      // Can be overridden per message; see Reply-To Address Resolution below.
      replyToEnvelope: false
    }
  ]
}
```

### Configuration Options

#### Address Pattern

The `addressPattern` field uses Java regular expressions to match recipient addresses. Common patterns:

- **Simple address**: `^robot@example\\.com$`
- **With optional token**: `^robot(\\+[^@]+)?@example\\.com$`
- **Multiple prefixes**: `^(robot|analysis|diagnostic)@example\\.com$`

#### Authorization

Bots use **IP-based** or **token-based** authorization to prevent abuse. Authorization succeeds if **either** condition is met:

##### IP Address Restrictions

The `allowedIps` array restricts which source IPs can trigger the bot:

- **Empty list**: IP restriction is disabled
- **Individual IPs**: `["127.0.0.1", "::1"]`
- **CIDR notation**: `["192.168.1.0/24", "10.0.0.0/8"]`

CIDR blocks are matched on the full prefix length for both IPv4 and IPv6, the same way as the connection whitelist. For example, `192.168.1.0/29` matches `192.168.1.0` to `192.168.1.7` only.

##### Token Authentication

The `allowedTokens` array provides an alternative authorization method using tokens embedded in bot addresses:

- **Empty list**: Token validation is disabled
- **Token list**: `["secret123", "token456", "mytoken"]`
- **Token extraction**: Tokens are extracted from addresses like `robot+token@example.com`
- **Format**: The token is the text between the first `+` and either the next `+` or the `@` symbol

**Example**:
```json5
{
  addressPattern: "^robot(\\+[^@]+)?@example\\.com$",
  allowedIps: [],  // No IP restriction
  allowedTokens: ["secret123", "token456"],
  botName: "session"
}
```

With this configuration:
- `robot+secret123@example.com` → **Authorized** (valid token)
- `robot+token456@example.com` → **Authorized** (valid token)
- `robot+wrongtoken@example.com` → **Not authorized** (invalid token)
- `robot@example.com` → **Not authorized** (no token provided)

##### Combined Authorization

When **both** `allowedIps` and `allowedTokens` are configured, requests are authorized if **either** the IP matches **or** the token is valid:

```json5
{
  addressPattern: "^robot(\\+[^@]+)?@example\\.com$",
  allowedIps: ["192.168.1.0/24"],
  allowedTokens: ["secret123"],
  botName: "session"
}
```

With this configuration:
- Request from `192.168.1.100` with any address → **Authorized** (IP match)
- Request from `10.0.0.1` with `robot+secret123@example.com` → **Authorized** (token match)
- Request from `10.0.0.1` with `robot@example.com` → **Not authorized** (neither IP nor token match)

**Security Note**: If both `allowedIps` and `allowedTokens` are empty lists, **all requests are authorized**. This is not recommended for production environments.

#### Reply Source Default

| Option | Type | Default | Description |
|---|---|---|---|
| `replyToEnvelope` | boolean | `false` | Applies to the `session` and `email` bots. `false` prefers header addresses (Reply-To/From) with envelope MAIL FROM as a fallback; `true` prefers envelope MAIL FROM with header addresses as a fallback. Overridable per message; see Reply-To Address Resolution below. |
| `replyToBulk` | boolean | `true` for `email`, `false` otherwise | Applies to the `session` and `email` bots. Whether `Precedence: bulk`, `list` or `junk` and `List-Id` still get a reply; see Automatic Reply Rules below. |

#### Report Bot Endpoint Options

The `dmarc`, `tlsrpt`, and `forensic` bots support forwarding parsed reports to an HTTP endpoint.

| Option | Type | Default | Description |
|---|---|---|---|
| `endpoint` | string | `""` | Full URL to receive parsed report JSON. |
| `insecure` | boolean | `false` | Skip TLS certificate validation (development only). |
| `authType` | string | `"none"` | Authentication type: `"none"`, `"basic"`, `"bearer"`. |
| `authValue` | string | `""` | Auth value (`username:password` for basic, token for bearer). |
| `headers` | object | `{}` | Custom HTTP headers to include in endpoint calls. |

`authValue` and `headers` values support Magic replacement syntax (same behavior as webhooks).

Compressed reports are read up to 32 MiB once decompressed, and only the first 16 entries of a ZIP attachment are searched for the XML report. Larger or deeper attachments are logged and skipped, so a small compressed attachment cannot exhaust memory.

#### Report Bot Endpoint Retries

When an endpoint call fails with a connection error, a timeout, HTTP 408, HTTP 429 or any 5xx status, the report is kept on disk and sent again later, so an endpoint restart or outage does not lose reports. Reports skipped while the endpoint's circuit is open (after five failures in a row) are kept the same way. Other 4xx responses are logged and the report is dropped, since sending it again will not help.

- Waiting reports are stored one JSON file each under `<storage path>/bots/retry`, readable only by Robin's user. They survive a Robin restart.
- Headers are stored as they were sent, including `Authorization`, because Magic values come from the SMTP session that delivered the report.
- A background thread checks for due reports every `pollSeconds`. A success deletes the file. A failure schedules the next attempt with the same geometric backoff as the relay queue.
- Reports that run out of retries, pass `maxAgeSeconds`, or are refused by the endpoint on a retry move to `<storage path>/bots/dead` with their last error, and an error is logged.
- Endpoints must accept the same report twice, since a request that timed out may already have been stored. Robin Admin's DMARC, TLS-RPT and forensic endpoints deduplicate reports.

Configure retries with the optional `retry` object next to the `bots` list in `bots.json5`:

| Option | Type | Default | Description |
|---|---|---|---|
| `enabled` | boolean | `true` | Keep and retry failed reports. |
| `totalRetries` | number | `52` | Retries before giving up. |
| `firstWaitMinutes` | number | `1` | Wait before the first retry. |
| `growthFactor` | number | `2.0` | Each wait is the previous one multiplied by this factor. |
| `maxWaitSeconds` | number | `1800` | Longest wait between retries. |
| `jitterFraction` | number | `0.1` | Random variation applied to each wait. |
| `maxAgeSeconds` | number | `86400` | Give up this long after the first failure; `0` for no limit. |
| `maxPending` | number | `10000` | Reports allowed to wait on disk; further failed reports are logged and dropped. |
| `pollSeconds` | number | `30` | Seconds between checks for due reports. |

With the defaults, retries continue for about 24 hours: waits double from one minute to the 30 minute cap, then repeat every 30 minutes.

Retry counts are available under `botRetry` in the `/health` endpoint (see Health Metrics below).

#### Spam and Ham Reporting Options

The `learnspam` and `learnham` bots pass mail that users report to the learn API of an Rspamd controller. See Spam and Ham Reporting Bots below.

| Option | Type | Default | Description |
|---|---|---|---|
| `endpoint` | string | `""` | Base URL of the Rspamd controller, such as `http://rspamd:11334`, or of a service that keeps the reports, such as `https://admin.example.com/api/rspamd/reports`. Robin posts to `/learnspam` or `/learnham` on it. |
| `authType` | string | `"none"` | `"none"` sends `authValue` in the `Password` header, as the Rspamd controller expects. `"basic"` and `"bearer"` send it in the `Authorization` header, as for the report bots. |
| `authValue` | string | `""` | The controller's password, or the credentials for `authType`. Supports Magic replacement. Empty sends no header. |
| `headers` | object | `{}` | Custom HTTP headers to include. Values support Magic replacement. |
| `insecure` | boolean | `false` | Skip TLS certificate validation (development only). |
| `requireAuth` | boolean | `true` for `learnspam` and `learnham`, `false` otherwise | Answer only senders that authenticated in the SMTP session. Any bot may set it. |
| `wholeMessage` | boolean | `false` | Learn the report itself when it has no attached message. |
| `maxMessages` | number | `20` | Most attached messages learned from one report; the rest are left and a warning is logged. |

### Automatic Reply Rules

The `session` and `email` bots follow RFC 3834 so they cannot loop with other automatic responders or answer bulk mail:

- No reply is sent when the request has a null reverse path (`MAIL FROM:<>`) or an `Auto-Submitted` header other than `no`.
- Unless the bot's `replyToBulk` is `true`, no reply is sent either when the request has `Precedence: bulk`, `list` or `junk`, or a `List-Id` header. RFC 3834 asks this of personal responders; the `email` bot answers explicit, authorized requests to analyse mail, including campaign mail that always carries these headers, so `replyToBulk` defaults to `true` for it and `false` for the other bots.
- Replies carry `Auto-Submitted: auto-replied` and are sent with a null reverse path, so a failed reply is dropped rather than bounced. The `From` header is the bot address without its token or reply address, and DKIM signing uses its domain.

A reply can go to any address: the sieve reply address and the Reply-To and From headers are all chosen by the requester. Only an authorized request (matching `allowedIps` or carrying a valid token) reaches a bot, so keep these lists narrow and never leave both empty on an Internet-facing server.

## Available Bots

### Session Bot

**Bot Name**: `session`

**Address Pattern**: Typically uses `robotSession` as prefix

**Description**: Analyzes the complete SMTP session and replies with comprehensive diagnostic information.

**Response Includes**:
- Connection information (IP address, rDNS, EHLO/HELO)
- Authentication status and username
- TLS protocol and cipher information
- Envelope details (MAIL FROM, RCPT TO)
- Complete session data as JSON

**Reply-To Address Resolution**:

The Session Bot determines where to send the reply using the following priority:

1. **Sieve reply address**: Uses special format to embed reply address in the bot address itself
   - Format 1 (without token): `robotSession+localpart+domain.com@botdomain.com`
   - Format 2 (with token): `robotSession+token+localpart+domain.com@botdomain.com`
   - The reply address is encoded with `+` instead of `@`
   - Everything after the last pair of `+` symbols is the reply address
   - The first `+` in the reply part becomes the `@`
   - Token is optional if the sender IP is authorized
   - Examples:
     - `robotSession+admin+internal.com@example.com` → replies to `admin@internal.com`
     - `robotSession+abc+admin+internal.com@example.com` → replies to `admin@internal.com` (with token)
2. **Reply source override**: Switches between header and envelope addresses for this message only,
   regardless of the bot's `replyToEnvelope` default
   - Format 1 (without token): `robotSession+envelope@botdomain.com` or `robotSession+header@botdomain.com`
   - Format 2 (with token): `robotSession+token+envelope@botdomain.com` or `robotSession+token+header@botdomain.com`
   - `envelope` prefers the envelope MAIL FROM; `header` prefers Reply-To/From headers
   - Token, if present, must come first, same as the explicit reply address format above
3. **Header or envelope, per the bot's `replyToEnvelope` default** (see Reply Source Default above):
   - Default (`replyToEnvelope: false`): Reply-To header → From header → envelope MAIL FROM (fallback)
   - `replyToEnvelope: true`: envelope MAIL FROM → Reply-To header → From header (fallback)

**Example Usage**:

```bash
# Send test email to session bot
echo "Test email" | mail -s "Session Analysis" robotSession@example.com

# With custom reply address (without token, if IP is authorized)
echo "Test email" | mail -s "Session Analysis" \
  robotSession+admin+mydomain.com@example.com

# With token and custom reply address
echo "Test email" | mail -s "Session Analysis" \
  robotSession+mytoken+admin+mydomain.com@example.com

# Force this reply to use the envelope MAIL FROM, overriding the bot's default
echo "Test email" | mail -s "Session Analysis" robotSession+envelope@example.com

# Force this reply to use header addresses, overriding the bot's default
echo "Test email" | mail -s "Session Analysis" robotSession+header@example.com
```

### Email Analysis Bot

**Bot Name**: `email`

**Address Pattern**: Typically uses `robotEmail` or `emailcheck` as prefix

**Description**: Performs message-centric email deliverability and security analysis. It reports on the SMTP session that delivered the message, the envelope/header domains in the message, Rspamd authentication results, and receiving MX infrastructure for those domains.

For the complete standards mapping and check behavior, see [Email Analysis Bot Checks](email-analysis-checks.md).

**Analysis Includes**:

1. **Sending host identity**
   - Shows connecting IP, EHLO/HELO, PTR, forward-confirmed reverse DNS, and EHLO/PTR alignment.

2. **Reputation**
   - Checks the connecting IP against configured DNSBLs.
   - Checks the PTR hostname and its apex domain against configured DBL/SURBL providers immediately after the IP DNSBL result.
   - Checks message, DKIM, and EHLO domains against configured DBL/SURBL providers after the PTR checks.
   - Optionally checks domain age through RDAP.

3. **SPF, DKIM, and DMARC**
   - Translates Rspamd SPF/DKIM/DMARC symbols into explicit pass/warn/fail/error statuses.
   - Checks DKIM selector DNS and DMARC `_dmarc` DNS publication.

4. **MX receiving infrastructure**
   - Resolves MX records for message domains.
   - Checks MX target correctness, A/AAAA resolution, and port 25 reachability.
   - Probes the sender mailbox and configured administrative aliases with SMTP RCPT commands without sending DATA.

5. **Transport security**
   - Checks STARTTLS/certificate expiry on SMTP port 25.
   - Checks MTA-STS, TLSRPT, and DANE/TLSA publication.

6. **Message and spam analysis**
   - Reports Rspamd score and prominent symbols.
   - Checks common RFC 5322 headers and List-Unsubscribe / one-click unsubscribe headers where relevant.

**Reply-To Address Resolution**:

The Email Analysis Bot uses the same priority as Session Bot:

1. **Sieve reply address**: Embedded in bot address using + encoding
   - Format 1 (without token): `robotEmail+localpart+domain.com@botdomain.com`
   - Format 2 (with token): `robotEmail+token+localpart+domain.com@botdomain.com`
   - Token is optional if the sender IP is authorized
2. **Reply source override**: `robotEmail+envelope@botdomain.com` / `robotEmail+header@botdomain.com`
   (or `robotEmail+token+envelope@botdomain.com` / `robotEmail+token+header@botdomain.com` with a token),
   overriding the bot's `replyToEnvelope` default for this message only
3. **Header or envelope, per the bot's `replyToEnvelope` default** (see Reply Source Default above):
   - Default (`replyToEnvelope: false`): Reply-To header → From header → envelope MAIL FROM (fallback)
   - `replyToEnvelope: true`: envelope MAIL FROM → Reply-To header → From header (fallback)

**Example Usage**:

```bash
# Send test email to email analysis bot
echo "Test email" | mail -s "Email Analysis" robotEmail@example.com

# With token
echo "Test email" | mail -s "Email Analysis" robotEmail+mytoken@example.com
```

**Example Configuration**:

```json5
{
  bots: [
    {
      addressPattern: "^robotEmail(\\+[^@]+)?@example\\.com$",
      allowedIps: ["192.168.1.0/24"],
      allowedTokens: ["abc12345", "xyz98765"],
      botName: "email"
    }
  ]
}
```

**Report Format**:

The Email Analysis Bot generates a multipart report with both `text/plain` and `text/html` alternatives. Each check is grouped by category and includes a status, evidence, remediation where applicable, and standards references. The HTML variant uses colored status badges to make passes, warnings, failures, errors, and informational findings easy to scan.

### Spam and Ham Reporting Bots

**Bot Names**: `learnspam`, `learnham`

**Purpose**: Let users train Rspamd by reporting mail. A message sent to a `learnspam` address is learned as spam, one sent to a `learnham` address as ham (mail wrongly marked as spam).

**How users report**: attach the mail to a new message ("forward as attachment") and send it to the reporting address. Several mails can be attached to one report.

**What is learned**:

- Each attached message (`message/rfc822` part) is posted, as it was received, to the Rspamd controller: `POST <endpoint>/learnspam` or `POST <endpoint>/learnham`.
- A report with no attached message is not learned, and this is logged. A mail forwarded inline carries the reporter's own headers and wording, which would teach Rspamd the wrong thing. Set `wholeMessage: true` to learn such a report as it was sent.
- At most `maxMessages` attached messages are learned from one report.
- A message attached to an attached message is learned as part of that message, not on its own.

**Who may report**: by default only senders that authenticated in the SMTP session, so reports come from your own users through submission. A reporting address sent to without authentication is not treated as a bot address and is handled like any other recipient. `allowedIps` and `allowedTokens` apply as well when set. Set `requireAuth: false` only when another restriction is in place: anyone who can reach an open reporting address can change what Rspamd learns.

**Outcome**: no reply is sent. One log line per report names the address, the authenticated user and the session, and counts the messages learned, already known and failed. Rspamd answers HTTP 208 for a message it has already learned as that class; this counts as already known, not as a failure. A report whose controller call fails is not retried.

**What the endpoint is told**: every request carries `X-Robin-Report-Address` (the reporting address), `X-Robin-Reporter` (the authenticated user, left out when the sender did not sign in or the name cannot be sent as a header) and `X-Robin-Session` (the session UID). Rspamd ignores them.

**Reports through Robin Admin**: point `endpoint` at Robin Admin's `/api/rspamd/reports` in place of the controller. Robin Admin keeps each reported message with who reported it, has Rspamd learn it and lists it on its Rspamd training page, where a wrong report can be relabelled or removed. It answers as the controller does, so the outcome line reads the same. Sign in as for the DMARC, TLSRPT and forensic endpoints: `authType: "bearer"` with an API key that may ingest reports, or the ingestion secret in a custom header.

```json5
{
  addressPattern: "^spam@example\\.com$",
  allowedIps: [],
  allowedTokens: [],
  botName: "learnspam",
  endpoint: "https://admin.example.com/api/rspamd/reports",
  authType: "bearer",
  authValue: "{$secret:ROBIN_ADMIN_INGEST_KEY}"
}
```

**Rspamd setup** (when the endpoint is the controller itself): the controller worker must be reachable from Robin and accept the password given in `authValue`, or list Robin's address in its `secure_ip`. Rspamd treats learning as a privileged command, so give the password the controller accepts for it: its `enable_password` when one is set, otherwise its `password`.

**Example**:

```json5
{
  addressPattern: "^spam@example\\.com$",
  allowedIps: [],
  allowedTokens: [],
  botName: "learnspam",
  endpoint: "http://rspamd:11334",
  authValue: "{$rspamdControllerPassword}"
},
{
  addressPattern: "^ham@example\\.com$",
  allowedIps: [],
  allowedTokens: [],
  botName: "learnham",
  endpoint: "http://rspamd:11334",
  authValue: "{$rspamdControllerPassword}"
}
```

## Architecture

### Thread Pool

Bot processing uses a bounded thread pool to handle requests asynchronously:

- **Non-blocking**: SMTP connections are not held open during bot processing
- **Bounded**: At most `threads` messages are processed at once and `queueSize` more wait; idle threads stop after a minute
- **One task per message**: All bots matched by one message run in turn in one task
- **Overload**: Room for a message's bots is reserved before the message is delivered to any recipient. A message for bot addresses arriving while every thread is busy and `queueSize` messages wait is refused with a temporary failure (451), so its sender retries it; a warning is logged and the refusal is counted in `botPool.rejected` on `/health`. Other recipients of that message get it on the retry.
- **Shutdown**: Messages still running or waiting get `shutdownGraceSeconds` to finish. After that running bots are interrupted, the waiting messages are dropped without bot processing, and their number is logged as an error.

Configure the pool with the optional `threads`, `queueSize` and `shutdownGraceSeconds` values next to the `bots` list in `bots.json5`. `threads` and `queueSize` are read at startup: after a configuration reload `/health` shows the new `queueSize`, which takes effect at the next restart.

| Option | Type | Default | Description |
|---|---|---|---|
| `threads` | number | `8` | Threads processing bot messages. |
| `queueSize` | number | `1000` | Bot messages allowed to wait for a thread. |
| `shutdownGraceSeconds` | number | `30` | Seconds bot messages running or waiting at shutdown get to finish. |

### Thread Safety

Bot processing is designed to be thread-safe:

- **Session Cloning**: The SMTP session and envelope are cloned before being passed to the bot thread pool
- **Per-Bot EmailParser**: Each bot receives its own `EmailParser` instance created from the message source
- **Reference-Counted File Access**: File-backed messages use reference counting to ensure the backing file is not deleted until all consumers (main thread + bot threads) have released their references
- **Header Extraction**: Key email headers (Reply-To, From) are extracted and stored in the envelope for quick access
- **Async Processing**: Bots run asynchronously after the main SMTP transaction completes

This design ensures that bots can safely process emails of any size without:
- Copying large emails to memory
- Blocking the main SMTP thread  
- Racing with file cleanup

#### Reference Counting

When an email spills to disk (exceeds the in-memory buffer threshold), it uses `RefCountedFileMessageSource`:

1. Initial reference count is 1 (main thread owns the file)
2. When cloning for bot processing, `acquire()` increments the count
3. Each bot creates its own `EmailParser` from the message stream
4. When each consumer is done, `release()` decrements the count
5. File is automatically deleted when count reaches zero

### Health Metrics

Bot pool statistics are available via the `/health` endpoint:

```json
{
  "botPool": {
    "enabled": true,
    "type": "fixedThreadPool",
    "maxThreads": 8,
    "poolSize": 5,
    "activeThreads": 2,
    "queueSize": 0,
    "queueCapacity": 1000,
    "taskCount": 47,
    "completedTaskCount": 45,
    "rejected": 0
  },
  "botRetry": {
    "enabled": true,
    "pending": 3,
    "dead": 0,
    "oldestPendingEpochSeconds": 1795316400
  }
}
```

**Metrics**:
- `poolSize`: Current number of threads in the pool
- `activeThreads`: Number of threads actively processing
- `maxThreads`: The `threads` setting
- `queueSize`: Number of pending bot requests
- `queueCapacity`: The `queueSize` setting
- `taskCount`: Total number of bot processing tasks
- `completedTaskCount`: Number of completed tasks
- `rejected`: Messages for bot addresses refused since startup because bot processing was full
- `botRetry.pending`: Report endpoint requests waiting to be retried
- `botRetry.dead`: Report endpoint requests given up, kept under `<storage path>/bots/dead`
- `botRetry.oldestPendingEpochSeconds`: First failure time of the oldest waiting request, or `null`

## Storage Behavior

Bot addresses have special storage handling:

- **Skipped**: Bot recipient addresses are **not** saved to local mailbox storage
- **Processed**: Bots process the email and generate responses independently
- **Other recipients**: Non-bot recipients in the same email are stored normally
- **Dovecot LDA**: Bot addresses are excluded from Dovecot LDA processing
- **Local Storage**: Bot addresses are skipped when saving to recipient mailboxes

This prevents bot addresses from accumulating in mailboxes while ensuring legitimate recipients still receive their emails.

## Interaction with Other Features

### Blackhole

Bot addresses and blackhole filtering interact as follows:

- **Blackhole Check First**: Blackhole matching is performed before bot address checking
- **Blackholed Bots**: If a bot address matches blackhole rules, it will NOT trigger bot processing
- **No Bot Response**: Blackholed bot addresses are silently discarded without generating any response

This ensures that blackhole rules take precedence and prevents bot abuse through blackholed addresses.

### Proxy

Bot addresses and proxy routing are mutually exclusive:

- **Proxy Takes Priority**: If a recipient matches a proxy rule, it is forwarded to the proxy destination
- **No Bot Processing**: Proxied recipients do not trigger bot processing
- **Separate Flows**: Proxy and bot features operate independently

## Security Considerations

### Preventing Abuse

1. **IP Restrictions**: Limit bot access to trusted networks
2. **Token Authentication**: Use tokens in addresses for validation
3. **Combined Authorization**: Use both IP and token restrictions for defense in depth
4. **Rate Limiting**: Consider implementing rate limiting at the firewall level

### Example Secure Configuration

```json5
{
  bots: [
    {
      addressPattern: "^robotSession(\\+[^@]+)?@example\\.com$",
      allowedIps: ["192.168.1.0/24", "10.0.0.0/8"],
      allowedTokens: ["a1b2c3d4e5f6", "x9y8z7w6v5u4"],
      botName: "session"
    }
  ]
}
```

This configuration:
- Allows requests from internal networks (192.168.1.0/24, 10.0.0.0/8)
- Alternatively, allows requests with valid tokens from any IP
- Provides defense in depth with dual authorization methods

## Implementing Custom Bots

To create a new bot:

1. **Implement BotProcessor interface**:

```java
package com.mimecast.robin.bots;

public class MyCustomBot implements BotProcessor {
    @Override
    public void process(Connection connection, EmailParser emailParser, String botAddress) {
        // Your analysis logic here
    }

    @Override
    public String getName() {
        return "mybot";
    }
}
```

2. **Register in BotFactory**:

Edit `com.mimecast.robin.bots.BotFactory` and add your bot to the static initializer:

```java
static {
    registerBot(new SessionBot());
    registerBot(new MyCustomBot()); // Add your bot here
}
```

Then rebuild the project.

3. **Configure in bots.json5**:

```json5
{
  bots: [
    {
      addressPattern: "^mybot@example\\.com$",
      allowedIps: ["127.0.0.1"],  // Restrict to localhost for testing
      allowedTokens: [],
      botName: "mybot"
    }
  ]
}
```

## Troubleshooting

### Bot Not Triggering

1. **Check pattern matching**: Verify the regex pattern matches your address
2. **Check authorization**: Verify either the source IP is in allowedIps OR the address contains a valid token from allowedTokens
3. **Check IP restrictions**: If using allowedIps, verify the source IP is in the allowed list
4. **Check token**: If using allowedTokens, verify the address contains a valid token
5. **Check logs**: Look for bot detection and authorization messages in server logs

### No Response Received

1. **Check reply address resolution**: Verify Reply-To or From headers exist
2. **Check queue**: Bot responses are queued for delivery
3. **Check relay configuration**: Ensure relay queue is processing
4. **Check logs**: Look for bot processing errors

### Performance Issues

1. **Monitor thread pool**: Check `/health` endpoint for pool statistics
2. **Review bot complexity**: Complex analysis may slow processing
3. **Consider rate limiting**: Too many bot requests can overwhelm the pool

## Examples

### Basic Session Analysis

```bash
# Send email to session bot
cat << EOF | mail -s "Test" robotSession@example.com
This is a test email for session analysis.
EOF
```

### With Custom Reply Address

```bash
# Reply will go to admin@internal.com instead of sender
cat << EOF | mail -s "Test" \
  robotSession+abc123+reply+admin@internal.com@example.com
This is a test email for session analysis.
EOF
```

### Programmatic Usage

```python
import smtplib
from email.message import EmailMessage

msg = EmailMessage()
msg['Subject'] = 'Session Analysis Request'
msg['From'] = 'user@client.com'
msg['To'] = 'robotSession+token123@example.com'
msg.set_content('Please analyze this email.')

with smtplib.SMTP('mail.example.com', 25) as server:
    server.send_message(msg)
```

## Related Documentation

- [Server Configuration](../user/server.md)
- [Health Endpoints](endpoints.md)
- [Queue Management](queue.md)
- [Webhooks](webhooks.md)
