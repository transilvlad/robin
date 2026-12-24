Rspamd Integration
==================

Robin can be configured to scan emails for spam, phishing, and other malicious characteristics using Rspamd.

Configuration
-------------

Rspamd integration is configured in the `cfg/rspamd.json5` file.

Here is an example `rspamd.json5` file:

```json5
{
  enabled: false,
  host: "localhost",
  port: 11333,

  // Scan request timeout in seconds, including upload and response
  timeout: 30,

  // Enable SPF scanning.
  spfScanEnabled: true,

  // Enable DKIM scanning.
  dkimScanEnabled: true,

  // Enable DMARC scanning.
  dmarcScanEnabled: true,

  // Spam score threshold for rejecting emails
  // Emails with score >= rejectThreshold will be rejected with a 5xx error
  rejectThreshold: 7.0,

  // Preserve legacy discard behavior; set false for reject-only handling
  discardEnabled: true,

  // Verdict handling: "enforce" (default) rejects, defers or discards as below;
  // "tag" always accepts and keeps the verdict in the trace headers.
  onSpam: "enforce",

  // Spam score threshold for discarding emails
  // Emails with score >= discardThreshold will be silently discarded
  discardThreshold: 15.0
}
```

### Options

- **enabled**: A boolean to enable or disable Rspamd scanning. Defaults to `false`.
- **host**: The hostname or IP address of the Rspamd daemon. Defaults to `localhost`. When the name resolves to several addresses, such as a Compose service with replicas or a Kubernetes headless service, new connections go to each address in turn, IPv4 and IPv6 alike, and move to the next one when an address does not connect. Each address has an equal share of the `timeout` to accept the connection, at least a second, so one that drops connections leaves the others the rest of it. An address that did not connect in time, or that got a whole scan request and did not answer in time, such as a daemon that accepts connections but does not answer, is tried last for a minute. A scan of a large message that runs out of time while the message is still being sent does not count. A scan that times out at an address that is not tried last already also closes the idle keep-alive connections, so later scans open new connections rather than wait on one kept to that daemon. Scans that time out at it while it is tried last leave the connections to the other daemons alone, so a daemon slow under heavy load does not cost them their connections on every scan.
- **port**: The port number of the Rspamd daemon. Defaults to `11333`.
- **timeout**: Positive scan request timeout in seconds, including connection, upload and response. Defaults to `30`.
- **onFailure**: Action when Rspamd is unavailable or cannot return a usable scan. Defaults to `defer`; `continue` records the failure and continues without a Rspamd verdict, while `reject` returns a permanent `550`.
- **spfScanEnabled**: Enable SPF scanning. Defaults to `true`.
- **dkimScanEnabled**: Enable DKIM scanning. Defaults to `true`.
- **dmarcScanEnabled**: Enable DMARC scanning. Defaults to `true`.
- **rejectThreshold**: The spam score threshold at or above which an email is rejected with a `541 5.7.1 Spam detected` error. Defaults to `7.0`.
- **discardEnabled**: Enable threshold-based silent discard. Defaults to `true` for backward compatibility. The production suite explicitly sets `false`, so even very high scores receive a rejection.
- **discardThreshold**: The spam score threshold at or above which an email is silently discarded. Defaults to `15.0`.
- **onSpam**: Defaults to `enforce`, preserving current behavior. `tag` accepts spam verdicts regardless of action or score; scanner failures and required DKIM signing still follow their configured policies. Verdicts are recorded and included in configured inbound trace headers. Rspamd's own subject and header mutations still apply, so disable them in the selected profile if archived mail must remain unchanged.

For archive analysis, keep `traceHeaders.spam` enabled to include scores and verdicts in the copy. Tag mode flags `reject` and `discard` as spam and, with `onFailure: continue`, removes sender-supplied `X-Spam-*` headers after a failed scan.

Rspamd's authoritative `action` takes precedence over local numeric thresholds:
`reject` rejects, `soft reject` and `greylist` return a temporary `451`, `no action`
accepts, and `add header`/`rewrite subject` apply the trusted header mutations.
An explicit discard action is honored only when `discardEnabled` is true;
otherwise it rejects. Unknown actions and unsupported envelope modifications
defer instead of silently accepting a different result.

For legacy responses without an action, threshold-based spam handling works as follows:
- If `discardEnabled` and spam score >= `discardThreshold`: Email is accepted but silently discarded (no error to sender)
- Otherwise, if spam score >= `rejectThreshold`: Email is rejected with SMTP error
- If spam score < `rejectThreshold`: Email is accepted and processed normally

Discard stops further storage processing, mailbox delivery, bots, relay, RAW
webhooks and proxy DATA forwarding, and removes the buffered message. Enable it
only when intentional loss of matching mail is acceptable.

Scanner connection errors, timeouts, HTTP failures and malformed or missing
scores follow `onFailure`; the default temporary SMTP `451` is fail-closed.
Use `continue` only when Rspamd is optional for that mail flow: Robin records
the failed scan in its scanner results and audit log and proceeds without
treating the message as clean. Programmatic scan methods throw
`UncheckedIOException` for scan failures (file-read failures can also throw
`IOException`). A failed scan clears the previous result.

### Authenticated scanning and required DKIM signing

The scanner receives the actual peer IP, EHLO/HELO, reverse DNS, envelope sender,
every recipient as a repeated `Rcpt` header, and the verified principal in `User`
only after successful SMTP authentication. Direction is sent as `MTA-Tag`
(`inbound` or `outbound`). Optional `inboundSettingsId` and `outboundSettingsId`
select named Rspamd profiles. Disabling SPF or DMARC scanning sends the
corresponding `groups_disabled` settings. Disabling DKIM verification sends
`symbols_disabled: ["DKIM_CHECK"]`, not the `dkim` group: that group also contains
the signing callback `DKIM_SIGNED`. Verification controls must not disable signing,
including when `requireDkimSigning` is enabled.

For production, use Rspamd as the sole signer: leave Java `dkimSigning.enabled`
false and set `requireDkimSigning: true`. Configure Rspamd to sign authenticated
mail using its provisioned `local.d/dkim/<domain>.<selector>.key` files, not
unauthenticated/local-IP trust. Missing signing output, a disabled scanner, or an
unavailable key prevents authenticated outbound acceptance with a temporary
failure, regardless of `onFailure: "continue"`. A sender-supplied DKIM header
is not fresh signing proof.

When Java `dkimSigning` uses `backend: "native"`, Robin signs From, To, Cc,
Reply-To, Subject, Date, Message-ID, MIME-Version and Content-Type, and signs
From once more than it occurs so another From cannot be added. A key shorter than
1024 bits is treated as an invalid key: its signature is left out, the
`key_missing` failure is counted and an error is logged. Keys shorter than 2048
bits are logged as a warning.

Returned DKIM, authentication-result, and spam headers are applied to the actual
message source before mailbox/relay delivery. Header changes preserve existing
raw header bytes and the complete binary body, avoiding MIME reserialization
that would break signatures. Invalid header folding, From/Sender mutations,
unsupported envelope rerouting, or headers exceeding the one-MiB rewrite budget
defer explicitly. The scanner endpoint is a trusted internal service and must
not be exposed to untrusted callers that could supply their own `User` context.

### Robin's own DKIM signing

With `dkimSigning.enabled`, Robin signs outbound mail itself before queueing it,
with the selectors and keys of the sender domain that `keySource` gives:

- `"file"` (default): Robin looks up each sender domain's signing domains and
  selectors with `signingQuery` in the database at `jdbcUrl`, and reads each
  private key from `keyPath`, with `$domain` and `$selector` replaced. A key is
  read for every message, so a rotated key file is used at once, without a restart.
- `"robin-admin"`: Robin asks Robin Admin for the key, see below. It runs no
  `signingQuery` and reads no key file.

`keyPath` defaults to `/usr/local/robin/cfg/dkim/$domain.$selector.key`, inside
Robin's configuration directory, where Robin Admin's fleet agent delivers keys.

> **Upgrading:** `keyPath` used to be `/var/lib/rspamd/dkim/$domain.$selector.key`
> in the shipped `cfg/rspamd.json5`, and empty, which turned signing off, when not
> set. An install that sets `keyPath` itself keeps its keys where they are. One that
> took the shipped value, as the Docker image does with its built-in configuration,
> must move its key files to the new directory or set `keyPath` to the old path
> before upgrading: until then Robin sends its mail without those signatures and
> logs an ERROR for each, counted as `key_missing`. An empty `keyPath` no longer
> turns signing off: with signing enabled it stops startup and a reload with an
> error, as an empty `jdbcUrl` does with `keySource: "file"`; turn signing off
> with `enabled: false`.

Every node that signs needs every key. With key files and several nodes, mount
them from one source: a Kubernetes or Docker secret, Vault Agent or OpenBao Agent
templates, or a read-only network share. Robin Admin as the key source, or Rspamd
as the only signer, keeps the keys off the Robin nodes' disks altogether.

The lookup runs while the sender waits for the reply to its message. It waits up
to `connectionTimeoutMillis` (default 5000, 250 to 60000) for a database
connection and `socketTimeoutSeconds` (default 10, 0 to 600) for the answer; a
value out of bounds stops startup, and a reload, with an error.

#### Keys from Robin Admin

```json5
dkimSigning: {
  enabled: true,
  keySource: "robin-admin",
  robinAdmin: {
    url: "http://admin-backend:3001",
    apiKeyFile: "/run/secrets/robin_admin_dkim_api_key",
    // timeoutMillis: 5000,  // 250 to 60000
    // cacheSeconds: 60,     // 0 to 3600, 0 asks for every message
    // staleSeconds: 86400,  // 0 to 604800, 0 defers whenever Robin Admin fails
  }
}
```

For each outbound sender domain Robin asks
`GET {url}/api/dkim/signing-key?domain=<sender domain>`, with
`Authorization: Bearer <the contents of apiKeyFile, trimmed>`. The file is read
for every request, so a replaced key is used at once; while it cannot be read or
is empty, Robin asks nothing and sends unsigned, as with a refused key
(`key_unauthorized`). Robin Admin answers:

| Answer | Robin |
|--------|-------|
| 200 `{"domain", "selector", "pem"}` | Signs with that domain, selector and PEM key, through the configured `backend` |
| 404 | The domain has no active selector: its mail is not signed, and that is not a failure |
| 400 | As 404, with a warning logged once per domain |
| 401 or 403 | Robin's API key is refused: `key_unauthorized`, sent unsigned |
| Any other status, no answer within `timeoutMillis`, no connection, malformed JSON | Robin Admin's last answer for the domain, see below; with none, `lookup_failed`, deferred |

Each answer but a failed lookup is kept in memory per domain for
`cacheSeconds`, so a domain without a key does not cost a request per message,
and a rotated key is used within `cacheSeconds`.

Robin Admin is not a dependency of every message: while it fails, Robin uses
its last answer for the domain if that answer is no older than `staleSeconds`
(default 86400, a day). The domain's mail is signed with the last key, or sent
unsigned if Robin Admin last had no key for it or refused Robin's API key, as
it would have been. A warning is logged once per domain for each outage, the
use is not counted as a failure, and Robin Admin is asked again only after
`cacheSeconds`, so messages do not wait out `timeoutMillis` each. Only a domain
Robin has no answer for within `staleSeconds`, such as every domain right after
a restart while Robin Admin is down, is deferred (`lookup_failed`). With
`staleSeconds: 0` every failure defers. Answers are kept for whichever of
`cacheSeconds` and `staleSeconds` is longer, for at most 10,000 domains. The key is held in memory only:
it is never written to disk or logged, and neither is the API key. Robin follows
no redirects, so `url` must be Robin Admin's own address.

With `keySource: "robin-admin"` and signing enabled, startup and a reload stop
with an error when `url` is not an http or https URL, `apiKeyFile` cannot be read
or is empty, or `timeoutMillis`, `cacheSeconds` or `staleSeconds` is out of bounds.

A signature the lookup asks for is left out only when retrying cannot make it.
Sent unsigned, a message could fail its domain's DMARC policy; held, it waits
out the retry schedule and then bounces, so each failure goes the way that ends
it soonest:

| Failure | Message |
|---------|---------|
| The lookup fails (database down, slow or failing) | Deferred |
| Robin Admin down, slow or failing | Its last answer for the domain, up to `staleSeconds` old; with none, deferred |
| The signer fails (Rspamd answering with an error or not at all) | Deferred |
| The signer answers without a signature (Rspamd given a key it cannot use, or not set to sign with keys Robin sends) | Sent without that signature, logged at ERROR |
| The key file, or Robin Admin's key, is missing, unreadable or invalid | Sent without that signature, logged at ERROR |
| Robin Admin refuses Robin's API key (401 or 403) | Sent without the domain's signatures, logged at ERROR |

A deferred message is refused with a temporary failure, so its sender retries
it later. A key only an administrator can fix would hold every message of its
domain until each bounced, so Robin sends the message without that signature,
with its other signatures, and logs an ERROR naming the domain, the selector and
where the key comes from; a refused API key is logged with the sender domain. A key is invalid when it is empty or not base64; the native
signer takes PKCS8 RSA keys only. Rspamd checks its own keys, and reads PKCS8 and
PKCS1 RSA keys and the Ed25519 keys `rspamadm dkim_keygen` writes.

A bot response has no sender to retry it, so while the lookup or the signer
fails Robin keeps it in the store folder and tries again on the relay queue's
retry schedule; it is held in memory, so a restart drops it. A missing key or
a refused API key queues it without that signature at once, as it does other
outbound mail.

Robin counts the copies it signs, one for each relay session a message is sent
in, as `robin_dkim_signed_total{domain}` and each
signature it cannot make as `robin_dkim_signing_failures_total{domain,reason}`;
see [DKIM signing metrics](prometheus.md#dkim-signing-metrics).

### Authentication-Results and spam headers

Robin prepends its own trace headers to inbound messages, in the same rewrite as Rspamd's
header changes, before local delivery, the queue and relay. Submitted (outbound) mail gets none, so a sender's
login and scores are not exposed to recipients:

```
Authentication-Results: mx.example.com;
	iprev=pass policy.iprev=198.51.100.7 (mail.sender.example);
	spf=pass smtp.mailfrom=alice@sender.example;
	dkim=pass header.d=sender.example;
	dmarc=pass header.from=sender.example;
	arc=none
X-Spam-Status: No, score=0.90 required=6.00 action="no action"
X-Spam-Score: 0.90
```

- The authserv-id is the server `hostname`.
- A null sender's SPF result names its HELO identity: `smtp.helo=<name>`.
- `spf`, `dkim`, `dmarc` and `arc` come from Rspamd's symbols (`R_SPF_*`, `R_DKIM_*`,
  `DMARC_*`, `ARC_*`). A check Rspamd did not report is left out.
- `auth=pass smtp.auth=<user>` is added for authenticated sessions.
- `iprev` forward-confirms the client's reverse DNS name through Robin's DNS client.
  Private and loopback clients are not checked.
- With Rspamd disabled, the header still carries `auth` and `iprev`, or `none`.
- `X-Spam-Status` says `Yes` when Rspamd asked for the message to be marked, or its score
  reached the `add header` threshold; `X-Spam-Flag: YES` is added then. Unscanned mail
  gets no `X-Spam-*` headers.
- Per RFC 8601 section 5, an incoming `Authentication-Results` that claims Robin's
  authserv-id is removed; other hosts' results are kept. Incoming `X-Spam-Status`,
  `X-Spam-Score` and `X-Spam-Flag` are replaced when Robin scanned the message.

Both are on by default. Turn either off in `server.json5`, for example where messages are
archived as journals and must be stored exactly as received:

```json5
traceHeaders: {
  authenticationResults: false, // No Authentication-Results; incoming ones are left as they are.
  spam: false                   // No X-Spam-*; incoming ones are left as they are.
}
```

With both off Robin does not rewrite the message at all (a `Received` header is still
added on receipt, and Rspamd's own header changes still apply when Rspamd returns them).

How It Works
------------

Rspamd is a powerful spam filtering system that uses a variety of detection methods:

- **Bayesian filters**: Statistical analysis of email content
- **Heuristic rules**: Pattern matching based on known spam characteristics
- **SPF/DKIM/DMARC validation**: Email authentication checks
- **URL reputation**: Detection of malicious URLs
- **Phishing detection**: Identification of phishing attempts
- **Malware detection**: Integration with malware scanning engines

When an email is received and stored, Robin performs the following steps:

1. Scans the email with ClamAV (if enabled) for viruses
2. Scans the email with Rspamd (if enabled) for spam and phishing
3. If the email passes both scans, it is accepted and further processed
4. If either scanner detects a threat, the configured action is taken (reject or discard)

Programmatic Usage
------------------

### Using RspamdConfig

Robin provides a type-safe `RspamdConfig` class for accessing Rspamd configuration programmatically.

#### Accessing Configuration

```java
import com.mimecast.robin.config.server.RspamdConfig;
import com.mimecast.robin.main.Config;

// Get the Rspamd configuration
RspamdConfig rspamdConfig = Config.getServer().getRspamd();

// Check if Rspamd is enabled
if (rspamdConfig.isEnabled()) {
    System.out.println("Rspamd is enabled");
}

// Get connection details
String host = rspamdConfig.getHost();
int port = rspamdConfig.getPort();
int timeout = rspamdConfig.getTimeout();

// Check email authentication scanning options
boolean spfEnabled = rspamdConfig.isSpfScanEnabled();
boolean dkimEnabled = rspamdConfig.isDkimScanEnabled();
boolean dmarcEnabled = rspamdConfig.isDmarcScanEnabled();

// Get spam thresholds
double rejectThreshold = rspamdConfig.getRejectThreshold();
double discardThreshold = rspamdConfig.getDiscardThreshold();
```

#### Using Configuration with RspamdClient

```java
import com.mimecast.robin.config.server.RspamdConfig;
import com.mimecast.robin.main.Config;
import com.mimecast.robin.scanners.RspamdClient;

// Get configuration
RspamdConfig rspamdConfig = Config.getServer().getRspamd();

// Create client using configuration
RspamdClient rspamdClient = new RspamdClient(
    rspamdConfig.getHost(),
    rspamdConfig.getPort(),
    rspamdConfig.getTimeout()
);

// Configure scanning options from config
rspamdClient
    .setSpfScanEnabled(rspamdConfig.isSpfScanEnabled())
    .setDkimScanEnabled(rspamdConfig.isDkimScanEnabled())
    .setDmarcScanEnabled(rspamdConfig.isDmarcScanEnabled());

// Scan an email
Map<String, Object> result = rspamdClient.scanBytes(emailData);
```

### Using RspamdClient

The `RspamdClient` class provides a simple way to interact with the Rspamd daemon.

### Creating a Client

You can create a `RspamdClient` instance with the default constructor, which uses `localhost:11333`.

```java
RspamdClient rspamdClient = new RspamdClient();
```

Or you can specify the host and port.

```java
RspamdClient rspamdClient = new RspamdClient("rspamd.example.com", 11333);
```

### Checking Server Status

#### Pinging the Server

```java
boolean available = rspamdClient.ping();
if (available) {
    System.out.println("Rspamd server is available");
}
```

#### Getting Server Information

```java
var info = rspamdClient.getInfo();
if (info.isPresent()) {
    System.out.println("Rspamd version: " + info.get().get("version"));
}
```

### Scanning

The client can scan files, byte arrays, and input streams.

#### Scanning a File

```java
File file = new File("/path/to/email.eml");
Map<String, Object> result = rspamdClient.scanFile(file);

if ((Boolean) result.get("spam")) {
    System.out.println("Email is spam with score: " + rspamdClient.getScore());
}
```

#### Scanning a Byte Array

```java
byte[] data = ...;
Map<String, Object> result = rspamdClient.scanBytes(data);

boolean isSpam = rspamdClient.isSpam(data);
if (isSpam) {
    System.out.println("Content is spam");
}
```

#### Scanning an Input Stream

```java
InputStream inputStream = ...;
Map<String, Object> result = rspamdClient.scanStream(inputStream);

if ((Boolean) result.get("spam")) {
    System.out.println("Email is spam");
}
```

### Extracting Results

After scanning, you can extract detailed information about the scan.

#### Getting the Spam Score

```java
Map<String, Object> result = rspamdClient.scanBytes(emailData);
double score = rspamdClient.getScore();
System.out.println("Spam score: " + score);
```

#### Getting Detected Symbols

Rspamd assigns symbols (rule names) to emails based on what was detected. These can be used to understand why an email was flagged.

```java
Map<String, Object> symbols = rspamdClient.getSymbols();
for (Map.Entry<String, Object> entry : symbols.entrySet()) {
    System.out.println("Symbol: " + entry.getKey() + " Score: " + entry.getValue());
}
```

Common symbols include:
- `BAYES_SPAM` / `BAYES_HAM`: Bayesian filter results
- `PHISH`: Phishing attempt detected
- `DKIM_SIGNED` / `DKIM_VALID`: DKIM signature results
- `SPF_FAIL` / `SPF_PASS`: SPF check results
- `MISSING_MID`: Missing Message-ID header
- `SUSPICIOUS_RECIPS`: Suspicious recipient list

#### Getting the Complete Scan Result

```java
Map<String, Object> lastResult = rspamdClient.getLastScanResult();
System.out.println("Full scan result: " + lastResult);
```

### Email Authentication Options

The `RspamdClient` supports configuring email direction and authentication scanning options.

#### Setting Email Direction

```java
RspamdClient client = new RspamdClient();

// Set direction to INBOUND (default)
client.setEmailDirection(EmailDirection.INBOUND);

// Or set to OUTBOUND
client.setEmailDirection(EmailDirection.OUTBOUND);
```

#### Configuring Authentication Scanning

```java
// Enable/disable individual authentication checks
client.setSpfScanEnabled(true);    // Enable SPF checking
client.setDkimScanEnabled(true);   // Enable DKIM checking
client.setDmarcScanEnabled(true);  // Enable DMARC checking
```

### DKIM Signing (TODO)

Robin can be configured to sign outbound emails with DKIM signatures using Rspamd. DKIM signing requires:

1. **Private keys configured in Rspamd** - Pre-generated and stored on the Rspamd server
2. **Public keys published in DNS** - Must be available for recipients to verify
3. **Robin configuration** - Specify which domain and selector to use for signing

#### How DKIM Signing Works

When DKIM signing is enabled, Robin sends the configured domain and selector to Rspamd. Rspamd then:

1. Looks up the private key using the domain/selector combination
2. Generates a DKIM signature over the email headers and body
3. Adds the DKIM-Signature header to the email
4. Returns the signed email

**Important**: The private keys must already exist in Rspamd's keystore before Robin can use them. Robin only tells Rspamd which key to use; it does not provide the key itself.

#### Configuring DKIM Keys in Rspamd

DKIM keys are configured at the Rspamd server level, not in Robin. Here's how to set them up:

**1. Generate DKIM Key Pair (on Rspamd server)**

```bash
# Generate a 2048-bit RSA key pair
openssl genrsa -out example.com.default.key 2048

# Extract the public key
openssl rsa -in example.com.default.key -pubout -out example.com.default.pub
```

**2. Store Private Key in Rspamd**

Private keys are typically stored in `/etc/rspamd/dkim/` or as configured in Rspamd:

```bash
# Copy private key to Rspamd dkim directory
sudo cp example.com.default.key /etc/rspamd/dkim/

# Ensure proper permissions
sudo chmod 600 /etc/rspamd/dkim/example.com.default.key
sudo chown rspamd:rspamd /etc/rspamd/dkim/example.com.default.key
```

**3. Configure Rspamd DKIM Module**

In `/etc/rspamd/local.d/dkim_signing.conf`:

```conf
# Enable DKIM signing
enabled = true;

# Configure signing domains
sign_domains {
  "example.com" {
    # Path to private keys for this domain
    path = "/etc/rspamd/dkim/example.com";
    # Selector to use
    selector = "default";
  };
};

# Sign all outbound mail (optional)
sign_all = true;

# Use RELAXED/RELAXED canonicalization (recommended)
relaxed_sign = true;
```

**4. Publish Public Key in DNS**

Extract the public key value and publish it in DNS:

```bash
# Extract public key in DNS format
openssl rsa -in example.com.default.key -pubout -outform PEM
```

Publish as a TXT record at `default._domainkey.example.com`:

```dns
default._domainkey.example.com. 300 IN TXT "v=DKIM1; k=rsa; p=MIGfMA0GCSq..."
```

#### Using DKIM Signing in Robin

Once DKIM keys are configured in Rspamd, enable DKIM signing in Robin:

```java
RspamdClient client = new RspamdClient();

// Set outbound direction
client.setEmailDirection(EmailDirection.OUTBOUND);

// Enable DKIM signing
client.setDkimSigningOptions(
    "example.com",     // domain (must match Rspamd configuration)
    "default"          // selector (must match Rspamd configuration)
);

// Now when scanning, Rspamd will sign with DKIM
Map<String, Object> result = client.scanBytes(emailData);
```

#### Complete Example

```java
RspamdClient client = new RspamdClient("rspamd.example.com", 11333);

// Configure for outbound scanning and signing
client.setEmailDirection(EmailDirection.OUTBOUND);
client.setDkimSigningOptions(true, "example.com", "default");

// Scan and sign the email
Map<String, Object> result = client.scanBytes(emailData);

if ((Boolean) result.get("spam")) {
    System.out.println("Email was detected as spam");
} else {
    System.out.println("Email passed all checks and was signed");
}
```

#### Troubleshooting DKIM Signing

- **Signing not happening**: Check that the domain and selector match exactly with Rspamd configuration
- **"No private key found"**: Verify the key file exists at the path configured in Rspamd
- **Permission denied**: Check that the Rspamd process has read permission on the private key file
- **DNS verification fails**: Ensure the public key is correctly published in DNS and formatted properly
