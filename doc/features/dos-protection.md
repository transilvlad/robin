# DoS Protection Implementation

## Overview

This document describes the DoS (Denial of Service) protection features implemented in Robin MTA to defend against common SMTP server attacks including connection floods, slowloris attacks, command floods, and resource exhaustion.

The HTTP endpoints have their own protections (worker pools, request size and time limits, failed
login throttling, cross-site and host checks), described in [endpoints.md](endpoints.md).

Listener worker capacity is bounded by `maximumPoolSize`. When all workers are
busy, the newly accepted client is told `421` (on a plain listener; an implicit TLS
client expects a handshake) and its socket is closed, and the overload is logged and
counted as a connection-limit rejection. The acceptor never executes an SMTP session or
TLS handshake itself, and connection-tracking counts are released on rejection.
This capacity bound also applies to whitelisted clients and when optional DoS
controls are disabled.

The acceptor survives errors. A failed `accept()`, for example when the process
runs out of file descriptors, is retried after 100 ms and logged at most once a
minute while it lasts. An unexpected error while admitting one client closes only
that client's socket.

## Implementation Status

1. **ListenerConfig Extensions** (`ListenerConfig.java`)
   - Added 10 new configuration properties for DoS protection
   - All properties have sensible defaults
   - Can be disabled globally via `dosProtectionEnabled` flag

2. **ConnectionTracker Utility** (`ConnectionTracker.java`)
   - Thread-safe connection state tracking per IPv4 address or IPv6 address or prefix
   - Automatic cleanup of stale entries every 60 seconds
   - Tracks:
     - Active connections per IP and globally
     - Connection rate history with configurable time windows
     - Bytes transferred
   - Zero-configuration singleton pattern

3. **SmtpMetrics Extensions** (`SmtpMetrics.java`)
   - Added 6 new Micrometer counters for monitoring:
     - `robin.dos.ratelimit.rejection` - Rate limit violations
     - `robin.dos.connectionlimit.rejection` - Connection limit violations
     - `robin.dos.tarpit` - Tarpit delay applications
     - `robin.dos.slowtransfer.rejection` - Slow transfer disconnections
     - `robin.dos.commandflood.rejection` - Command flood disconnections
     - `robin.dos.stresstimeout` - Connections closed for a slow line while the listener was under stress
   - Integrated with both Prometheus and Graphite registries

4. **SmtpListener Connection Admission Control** (`SmtpListener.java`)
   - Validation on the connection's worker before the session starts, after an in-process
     per-IP check before thread pool submission
   - Enforces three levels of protection:
     - **Global connection limit** - Total concurrent connections across all IPs
     - **Per-IP connection limit** - Concurrent connections from single IP
     - **Connection rate limiting** - New connections per time window per IP
   - Rejected connections are logged and metered
   - Proper tracking on connect/disconnect for accurate counts

5. **EmailReceipt Command Rate Limiting** (`EmailReceipt.java`)
   - Per-connection sliding one-minute window (`CommandRateCounter.java`)
   - Connections sharing an IP, such as a provider's outbound relays, do not share a command budget
   - Commands over the limit wait the tarpit delay, so a connection sending flat out runs at about the limit
   - Connections over the limit are closed with 421 while the listener is under stress, or with no tarpit delay
   - Commands are tracked before processing to catch floods early

6. **Configuration Files** (`server.json5`)
   - Updated all three listener configs (smtp, secure, submission)
   - Documented all DoS protection parameters with sensible defaults
   - Settings can be tuned per-listener for different threat models

7. **SlowTransferOutputStream** (`SlowTransferOutputStream.java`)
   - Standalone output stream wrapper for detecting slowloris attacks
   - Tracks DATA/BDAT transfer rates in real-time
   - Enforces minimum bytes/second and maximum timeout
   - Checks transfer rate every 5 seconds after 5-second grace period
   - Integrated with ConnectionTracker for metrics

8. **ServerData Slow Transfer Protection** (`ServerData.java`)
   - Integrated SlowTransferOutputStream into DATA command processing
   - Wraps storage client output stream when DoS protection enabled
   - Automatically detects and rejects slow transfers
   - Metrics tracked via SmtpMetrics.incrementDosSlowTransferRejection()

## Configuration Reference

### Authenticated submission limits

The root `submissionLimits` policy is opt-in (`enabled: false` by default) and
independent of listener IP controls. It charges the verified AUTH principal and,
for email-shaped principals, its account domain, not the envelope sender or the
peer IP. Delegated senders cannot evade a principal's budget; clients sharing a
Roundcube proxy or NAT do not share an account budget. Existing listener/IP
limits still apply and must be sized separately for trusted shared proxies.

```json5
submissionLimits: {
  enabled: true,
  windowSeconds: 3600,
  account: {
    messages: 200,
    recipients: 1000,
    bytes: 104857600,
    concurrentConnections: 5,
    authFailures: 20
  },
  domain: {
    messages: 2000,
    recipients: 10000,
    bytes: 1073741824,
    concurrentConnections: 50
  }
}
```

Missing individual budgets or zero mean unlimited, subject to bounded tracker
capacity. Unknown keys, malformed sections, fractional/overflowing/negative
budgets, and nonpositive/overflowing windows fail explicitly; `enabled` must be
a JSON boolean.
Counters use monotonic, per-key windows, not calendar-hour resets. Message
attempts are charged after sender authorization and before MAIL acceptance.
Each RCPT attempt costs at least one recipient; managed aliases additionally
reserve newly expanded recipients before mutating the envelope. Rejected later
processing, RSET, or reconnecting do not refund already charged attempts/bytes.

Both DATA and BDAT charge content bytes before writing accepted chunks, including
blackholed messages, but exclude the server-generated Received header. Byte
quota exhaustion/unavailability emits `451` and closes the connection so unread
content cannot become SMTP commands; no storage processor or delivery accepts
that message. Before closing, Robin reads and drops what the client still sends
for up to 5 seconds and 1 MB, so the client gets the reply rather than a reset. Message limits return `451`, recipient limits `452`, and AUTH
admission limits `454`. Failed passwords are tracked only for the named account,
never the whole domain/IP. Unverified failure tracking has its own bounded map
so arbitrary login names cannot exhaust the verified-submission tracker.

An attacker who knows a login name can deliberately exhaust that account's
failed-password allowance and deny its legitimate login until the window
expires. Choose `authFailures` and `windowSeconds` for that availability
tradeoff, or set `authFailures: 0` to disable this account lockout. This is not
proof of general brute-force immunity; retain and tune the separate listener/IP
controls.

Concurrent sessions are admitted only after password verification and released
on disconnect, independent of message-spool auto-deletion. Window rollover does
not forget still-active sessions.

With distributed rate limiting enabled (`distributed-rate.json5`), every node
sharing its Redis shares these budgets, sessions and failed-login counts, so N
nodes do not give an account N times its budget. A session holds a slot in Redis
that its node renews, and a stopped node's slots are freed after `leaseSeconds`
(default `60`). Uploaded bytes are reserved in blocks of 64 KiB, and what a
message did not use is given back when it ends. While that Redis cannot be
reached, each node falls back to its own counts, which include the sessions it
admitted through Redis, charges uploads by the byte, and counts the calls that
tried Redis and failed in `robin_distributed_store_error_total`.

Failed logins are counted per login name, which the client may make up, so
each node counts at most 10,000 names a window in Redis and the failures of
further names in its own bounded map, logging a warning at most once a window.
A flood of made-up names then cannot fill Redis, but an account first attacked
after one is locked on each node separately, not across the cluster, until the
window ends.

Without it, quotas are process-local and not persistent; process restart resets
rate counters. Both local counter maps and active-session tracking are bounded
to 10,000 entries each; capacity exhaustion defers affected operations rather
than silently bypassing limits. Activate admission limits with a listener
restart: already-authenticated connections are not retroactively admitted. SMTP
device credentials and domain-wide failed-login lockouts are not implemented
here.

### DoS Protection Parameters

| Parameter | Default | Description |
|-----------|---------|-------------|
| `dosProtectionEnabled` | `true` | Master switch for all DoS protections |
| `maxConnectionsPerIp` | `10` | Maximum concurrent connections from one IP (0=disable) |
| `maxTotalConnections` | `100` | Maximum total concurrent connections on the node (0=disable) |
| `rateLimitWindowSeconds` | `60` | Time window for measuring connection rate |
| `maxConnectionsPerWindow` | `30` | Maximum new connections per IP within window (0=disable) |
| `maxCommandsPerMinute` | `100` | Maximum SMTP commands per connection per minute (0=disable) |
| `minDataRateBytesPerSecond` | `10240` | Minimum DATA/BDAT transfer rate in B/s (0=disable) |
| `maxDataTimeoutSeconds` | `300` | Absolute maximum time for DATA and for each BDAT chunk |
| `commandTimeoutSeconds` | `300` | Maximum time to receive one command line, however slowly it trickles in (0=disable). A client that sends nothing at all is closed sooner: after 30 seconds, or 120 during DATA and BDAT |
| `sessionTimeoutSeconds` | `1800` | Connection age after which no further command is read (0=disable) |
| `stressCommandTimeoutSeconds` | `10` | Maximum time to receive one command or DATA line while the listener is under stress (0=disable) |
| `stressThresholdPercent` | `80` | Share of `maxTotalConnections`, or of the listener's `maximumPoolSize`, at which the listener is under stress (0=disable) |
| `tarpitDelayMillis` | `1000` | Delay before serving each command over `maxCommandsPerMinute` (0=close the connection instead) |

### Worker Pool Sizing

Each SMTP session holds one platform worker thread from its listener's pool for
its whole life. If `maximumPoolSize` is close to `maxConnectionsPerIp`, one or two
client IPs at their per-IP limit occupy every worker and everyone else is
refused. The shipped configuration therefore uses `maximumPoolSize: 100` on port
25 with `maxConnectionsPerIp: 10` and `maxTotalConnections: 100`, so at least ten
client IPs are needed to fill a listener.

`maxTotalConnections` counts sessions across all listeners of the node, so keep
it at or below each listener's `maximumPoolSize`; then the node-wide limit, not
the pool, decides who is refused. A listener whose `maximumPoolSize` is below
`maxTotalConnections` logs a warning at startup, as its pool refuses clients
first, without regard to per-IP limits. Each listener holds the node's sessions
to its own `maxTotalConnections`, so listeners that all allow the same number
refuse clients together: sessions on port 25 alone could then keep every user
from submitting mail. The shipped configuration therefore allows 130 on ports 465
and 587, with `maximumPoolSize: 130`: mail arriving on port 25 stops at 100
sessions on the node, and 30 stay free for submission. Memory follows the largest
`maxTotalConnections`: each
session buffers up to `storage.messageBufferMaxBytes` (1 MB by default) in heap
before spilling to disk, and scanners read finished messages into memory. The
image sizes the heap to 60% of the container's memory limit; with a 1 GB heap
and typical message sizes, 130 sessions leave ample headroom. Raise the memory
limit before raising `maxTotalConnections` well beyond that.
Thread stacks are reserved outside the heap (about 1 MB each, committed on use).

### IPv6 Client Grouping

Per-IP limits (`maxConnectionsPerIp`, `maxConnectionsPerWindow`) count IPv6
clients per network prefix of `ipv6PrefixLength` bits, a root setting in
`server.json5`. The default, `128`, counts each address on its own, as IPv4
clients are counted. IPv4 clients, including IPv4-mapped IPv6 addresses, are
always counted per IPv4 address. Log lines keep the full client address. A
value that is not from 1 to 128 stops startup, and a reload with one keeps the
configuration in use.

A shorter prefix stops one client from rotating through the addresses of its
network to get a fresh budget for every connection, but it also makes large
senders share one budget: a big mailbox provider runs many outbound relays in
one /64, often at its lowest addresses, so even Postfix's /84 groups them. With
the default limits of 10 connections and 30 a minute, such a provider's relays
would be refused and its mail deferred. Use `64` only when clients rotating
addresses are a real problem, and raise `maxConnectionsPerIp` and
`maxConnectionsPerWindow` with it; Postfix, grouping by /84, allows 50
connections per client. Whatever the prefix, `maxTotalConnections` still bounds
the connections of all clients together.

```json5
{
  ipv6PrefixLength: 64,
  smtpConfig: { maxConnectionsPerIp: 50, maxConnectionsPerWindow: 150 /* ... */ }
}
```

To exempt known large senders instead, list their published address ranges in
`whitelist.json5`. Whitelisted clients bypass every per-IP and node-wide
connection limit, the command rate limit, the stress timeout and RBL checks. The
worker pool (`maximumPoolSize`) still bounds them, and so do the time limits, as a
peer that hangs holds a worker whoever it is: `commandTimeoutSeconds`,
`sessionTimeoutSeconds`, `minDataRateBytesPerSecond` and `maxDataTimeoutSeconds`.

### Example Configuration

```json5
smtpConfig: {
  // ...existing settings...
  
  // DoS Protection
  dosProtectionEnabled: true,
  maxConnectionsPerIp: 10,
  maxTotalConnections: 100,
  rateLimitWindowSeconds: 60,
  maxConnectionsPerWindow: 30,
  maxCommandsPerMinute: 100,
  minDataRateBytesPerSecond: 10240,
  maxDataTimeoutSeconds: 300,
  commandTimeoutSeconds: 300,
  sessionTimeoutSeconds: 1800,
  stressCommandTimeoutSeconds: 10,
  stressThresholdPercent: 80,
  tarpitDelayMillis: 1000
}
```

### Sharing limits between nodes

With `enabled: true` in `distributed-rate.json5`, every node using the same
Redis shares its connection counts and rate windows, submission limits and
queue destination concurrency. Without it, each node limits on its own.

With Redis, limits on a sender hold across the cluster, and limits on a node's
own capacity stay per node, so adding a node adds capacity:

| Limit | With Redis |
|-------|------------|
| `maxConnectionsPerIp` | Across the cluster |
| `maxConnectionsPerWindow` | Across the cluster |
| Submission limits | Across the cluster |
| Queue `maxConcurrentPerDestination` | Across the cluster |
| `maxTotalConnections` | Per node |
| Adaptive rate limiting | Per node: a node's own connections against its `maxTotalConnections` |
| `maxCommandsPerMinute`, `minDataRateBytesPerSecond`, `maxDataTimeoutSeconds`, tarpitting | Per connection |

| Setting | Default | Description |
|---------|---------|-------------|
| `host`, `port` | `localhost`, `6379` | The Redis to share |
| `user`, `password` | empty | Its ACL user, or the default user, and password |
| `tls` | `false` | Connect to Redis and its sentinels with TLS |
| `sentinel` | none | Find the Redis through Redis Sentinel |
| `keyPrefix` | `robin:conn:` | Prefix of every key written |
| `poolMaxTotal` | `10` | Pooled Redis connections, per store, 1 to 1000 |
| `keyTtlSeconds` | `600` | Expiry of connection counts and windows, 1 to 86400 |
| `leaseSeconds` | `60` | How long a stopped node's counts and slots still count, 3 to 3600 |
| `timeoutMillis` | `500` | Longest wait for a pooled connection, to connect, and for each reply, 50 to 30000 |
| `retrySeconds` | `5` | How long Redis is left alone after a call failed, 1 to 300 |

A value out of these bounds stops the node from starting, and a reload that
sets one keeps the configuration it replaces.

With TLS, the Redis certificate must be trusted by the JVM, through
`javax.net.ssl.trustStore` for a private certificate authority, and must name
the host Robin connects to, or the address Sentinel gives for the master.

To keep sharing limits through the loss of a Redis server, run Redis with
replicas under Redis Sentinel, or Valkey Sentinel, and name the master and the
sentinels instead of `host` and `port`:

```json5
{
  enabled: true,
  user: "robin",
  password: "{$secret:REDIS_PASSWORD}",
  tls: true,
  sentinel: {
    master: "robin-limits",
    nodes: ["sentinel-1:26379", "sentinel-2:26379", "sentinel-3:26379"],
    user: "robin-sentinel",
    password: "{$secret:REDIS_SENTINEL_PASSWORD}"
  }
}
```

The sentinels are asked for the master on the first call, not at startup, so a
node starts while they are unreachable and uses its own limits until they
answer. One call at a time asks them, and other calls meanwhile use the node's
own limits at once rather than wait for it. When they fail over, calls to the old master fail and use each node's
own limits for `retrySeconds`, then go to the new master. The ACL user given to
the sentinels needs to subscribe to their channels.

Each node counts its own active connections, per IP and in total, and Redis
holds each node's count per IP: a node that crashes stops counting once its
heartbeat expires, after `leaseSeconds`, and a count write lost while Redis was
unavailable, or refused by it, is corrected by the node's next heartbeat. A node
counts at least its own connections, so its limits hold when Redis is back
after it restarted empty.

Redis being down, unreachable or hung does not stop mail. Each step of a Redis
call waits at most `timeoutMillis`: for a pooled connection, to connect, and for
each reply, so a check of a few commands against a hung Redis takes a few times
`timeoutMillis` at most. Once one call fails, calls use each node's own counts
and limits at once, without trying Redis, and after `retrySeconds` a single call
tries it again. The outage is logged when it starts and when it ends. Each call
that tried Redis and failed is counted in `robin_distributed_store_error_total`;
the calls that use the node's own counts at once are not, so an outage adds
about one every `retrySeconds` for each of the node's two stores: alert on any
increase, not on a rate. While it lasts, limits hold per node, so a cluster of N
nodes allows up to N times a limit. Afterwards, each node restores the slots its
running sessions and deliveries held before, so until they end, a limit may be
passed by the slots taken meanwhile on nodes that could still reach Redis. The
sessions and deliveries a node admitted during the outage, and the failed logins
it counted, go on counting on that node until they end, and on no other. The
messages, recipients and bytes charged during it are not added to the shared
budgets, so an account may spend up to its budget again in that window.

A call that finds every pooled connection in use for `timeoutMillis` uses the
node's own limits for that call alone, since Redis is answering, just not fast
enough for the load. It is counted as a failed call and logged at most once a
minute; raise `poolMaxTotal` if it recurs. When more calls than `poolMaxTotal`
find no free connection within one `timeoutMillis`, Redis is too slow for the
load, and it is treated as unavailable, as when a call fails, so connections
stop waiting on it until a single call tries it again after `retrySeconds`.
Calls that were already running when an outage started do not end it; only
that call does.

A call Redis answers with an error, such as `WRONGTYPE` for a key of another
type, a script error or `OOM` when Redis is out of memory, also uses the node's
own limits for that call alone, since Redis is reachable. It is counted as a
failed call and logged at most once a minute.

Connection limits, adaptive ones included, are checked on the worker that serves
the connection, not on the thread accepting connections, so a slow Redis never
holds up accepting connections. No lock is held while Redis is read, so the
checks of connections from different addresses run side by side, each holding
its own worker for as long as Redis takes, at most a few times `timeoutMillis`.
Connections from one address being checked together count against its per-IP
limits as taken, so the per-IP limit holds exactly on each node, and connections
being admitted together count against the global limit, so it holds on each
node too. An address that already has as many connections on the node as its
configured per-IP limit allows is rejected at once, before any check that reads
Redis: by the accepting thread, or, for a connection through a trusted load
balancer, by the worker that reads its PROXY protocol header. So a flood from
one address cannot hold every worker.

## Protection Mechanisms

### 1. Connection Flood Protection

**Threat**: Attacker opens many concurrent connections to exhaust server resources.

**Defense**:
- Global connection limit prevents total resource exhaustion
- Per-IP connection limit prevents single source from monopolizing resources
- Connections from an address already at its per-IP limit on the node are rejected immediately, without taking a worker
- A connection refused because the node is at `maxTotalConnections`, or because every worker of the listener is busy, is
  told `421 4.3.2 Too busy, try again later` before it is closed, so the sending server retries later; implicit TLS
  listeners close without a reply, as their clients expect a TLS handshake first
- Metrics track rejection rates for monitoring

**Example Scenario**:
```
- IP 192.168.1.100 attempts 15 connections
- First 10 connections accepted (maxConnectionsPerIp=10)
- Connections 11-15 rejected with metric increment
- Connection rejection logged: "per-IP connection limit reached (10/10 connections)"
```

### 2. Connection Rate Limiting

**Threat**: Attacker rapidly opens and closes connections to exhaust connection handling.

**Defense**:
- Sliding window tracks new connections per IP over time
- Rate limit prevents rapid connection cycling
- History automatically cleaned up to prevent memory growth

**Example Scenario**:
```
- IP 203.0.113.50 opens 35 connections in 60 seconds (maxConnectionsPerWindow=30)
- First 30 connections accepted
- Connections 31-35 rejected with rate limit metric
- Connection rejection logged: "rate limit exceeded (35 connections in 60s window)"
```

### 3. Command Flood Protection

**Threat**: Attacker sends commands rapidly to consume CPU and delay legitimate traffic.

**Defense**:
- Commands tracked per connection per minute
- Each command over the limit waits `tarpitDelayMillis` before it is served, so a connection sending
  flat out, attacker or bulk sender, runs at about `maxCommandsPerMinute` and is not cut off
- While the listener is under stress (see Slowloris), a connection over the limit is closed with
  `421 4.7.0` instead, so it does not hold a worker; a legitimate sender tries again later
- With `tarpitDelayMillis: 0` a connection over the limit is always closed with `421 4.7.0`

**Example Scenario**:
```
- Connection sends 120 commands in 60 seconds (maxCommandsPerMinute=100)
- First 100 commands processed normally
- Commands 101-120 each wait 1000ms, then are processed
- Under stress, command 101 is answered with 421 and the connection closed; the client tries again later
```

### Per-Connection Error Limit

**Threat**: Attacker guesses passwords over one connection.

**Defense**:
- `errorLimit` (default 3) bounds the errors a connection may make before it is closed
- Invalid or unknown commands and permanently refused (5xx) AUTH attempts count
- Temporary (4xx) AUTH refusals do not count, including the `454` given when the authentication
  backend cannot be reached, as that is not a wrong password
- Refused RCPTs do not count: a legitimate message to a few departed users would otherwise lose its
  connection before DATA on every retry. Address harvesting stays bounded by `transactionsLimit`,
  `recipientsLimit` and `maxCommandsPerMinute`

### 4. Slowloris Protection

**Threat**: Attacker sends commands or DATA/BDAT payload extremely slowly to hold connections open.
The socket timeout restarts on every read, so one byte sent before each timeout would hold a worker forever.

**Defense**:
- SlowTransferOutputStream wrapper monitors transfer rate during DATA, blackholed DATA included, and each BDAT chunk
- Minimum bytes/second enforced (default 10 KB/s)
- Absolute maximum timeout prevents indefinite hangs (default 300s); it is also a read deadline,
  so data trickled without ever ending a line is cut off too
- Rate checked every 5 seconds after 5-second grace period, both counted from the first byte of the
  message or chunk: the time a client takes to start sending is bounded by the timeouts, not the rate
- Each command line must arrive within `commandTimeoutSeconds` (default 300s) and no command is read
  once the connection is `sessionTimeoutSeconds` old (default 1800s)
- A client that sends nothing is closed with `421` after 30 seconds, or 120 during DATA and BDAT,
  whatever `commandTimeoutSeconds` is: that setting bounds a line that keeps arriving
- A TLS handshake, on the secure port or after STARTTLS, must end within the same deadline as a command
  line; it reads the socket directly, so the connection is closed at that deadline. The secure port's
  handshake counts towards `sessionTimeoutSeconds`
- While a listener is under stress, each command line, the first command after the greeting and each DATA line must
  arrive within `stressCommandTimeoutSeconds` (default 10s), as Postfix shortens `smtpd_timeout` under stress. A
  listener is under stress while the node's connections are at or above `stressThresholdPercent` (default 80%) of
  `maxTotalConnections`, or its own busy workers are at or above that share of its `maximumPoolSize`, whichever
  limit is nearer. Stress is checked at every read against the time the line started, so connections already
  waiting when stress begins are cut short too. BDAT chunk payloads are bounded by the slow transfer checks instead;
  the commands between chunks are bounded by the stress timeout. Whitelisted clients are exempt
- A stress timeout replies `421 4.4.2 Timeout` like the other deadlines, is recorded with termination reason
  `timeout`, logged as a line not read while the server is under stress, and counted in `robin.dos.stresstimeout`
- A read still waiting a second past its deadline or stress timeout has its connection closed without a reply,
  so a client that sends nothing, or a TLS record a byte at a time, is cut off as well
- A reply the client does not take within the socket timeout closes the connection, so a client that sends
  commands and reads nothing does not hold a worker
- Deadline breaches reply `421 4.4.2 Timeout` and close the connection at once. Only reads from the client
  count: a timeout talking to storage, a scanner or a proxy is handled as that failure, not as a client timeout
- A slow transfer is refused with `451` and closed after reading and dropping what the client still
  sends for up to 5 seconds and 1 MB, so the client gets the reply rather than a reset
- The rest of a DATA message refused while it arrives is held to the same rate, and to as many bytes as
  the message size limit (at least 1 MB); a longer rest gets the reply and the connection is closed
- Integrated with ConnectionTracker to record metrics

**Example Scenario**:
```
- Client sends DATA at 5 KB/s (below 10 KB/s minimum)
- After 5 seconds grace period, rate check begins
- Transfer rate: 5000 bytes in 10s = 500 B/s (too slow)
- Client receives `451 4.3.2 Internal server error [...] Slow transfer detected` and the connection is closed
- Metric: robin_dos_slowtransfer_rejection_total incremented
- Log: "Slow transfer detected for 203.0.113.100: 5000 bytes in 10s (500 B/s, minimum: 10240 B/s)"
```

## Monitoring and Alerting

### Prometheus Metrics

All DoS metrics are exposed at `/metrics` endpoint:

```prometheus
# Connection rejections due to limits
robin_dos_connectionlimit_rejection_total

# Connection rejections due to rate limiting  
robin_dos_ratelimit_rejection_total

# Tarpit delays applied
robin_dos_tarpit_total

# Slow transfer disconnections
robin_dos_slowtransfer_rejection_total

# Command flood disconnections
robin_dos_commandflood_rejection_total

# Slow lines cut short while the listener was under stress
robin_dos_stresstimeout_total
```

### Recommended Alerts

```yaml
# Alert on high connection rejection rate
- alert: HighConnectionRejectionRate
  expr: rate(robin_dos_connectionlimit_rejection_total[5m]) > 10
  annotations:
    summary: "High DoS connection rejection rate detected"

# Alert on rate limiting activity
- alert: RateLimitingActive
  expr: rate(robin_dos_ratelimit_rejection_total[5m]) > 5
  annotations:
    summary: "Rate limiting actively rejecting connections"

# Alert on command flood attacks
- alert: CommandFloodDetected
  expr: increase(robin_dos_commandflood_rejection_total[1m]) > 0
  annotations:
    summary: "Command flood attack detected and mitigated"
```

### Log Messages

DoS protections generate structured log messages:

```
WARN  - Rejecting connection from 192.168.1.100: per-IP connection limit reached (10/10 connections)
WARN  - Rejecting connection from 203.0.113.50: rate limit exceeded (35 connections in 60s window)
WARN  - Disconnecting 198.51.100.25: 101 commands/min (limit: 100) while the server is under stress
```

## Tuning Guidelines

### High Volume Legitimate Traffic

For servers with high legitimate traffic:

```json5
smtpConfig: {
  maxConnectionsPerIp: 50,           // Higher for mail gateways
  maxTotalConnections: 500,          // Scale with available memory
  maximumPoolSize: 500,              // A worker for each, see Worker Pool Sizing
  maxConnectionsPerWindow: 100,      // Allow bursts
  maxCommandsPerMinute: 200,         // Bulk mail senders need more
  tarpitDelayMillis: 500             // Slow less over the limit
}
```

### Strict Security Posture

For servers under active attack:

```json5
smtpConfig: {
  maxConnectionsPerIp: 3,            // Very restrictive
  maxTotalConnections: 50,           // Limit total exposure
  maxConnectionsPerWindow: 10,       // Slow down attackers
  maxCommandsPerMinute: 50,          // Lower threshold
  tarpitDelayMillis: 5000            // Slow hard over the limit
}
```

### Testing/Development

For development environments:

```json5
smtpConfig: {
  dosProtectionEnabled: false        // Disable all protections
}
```

## Troubleshooting

### Legitimate Traffic Rejected

**Symptom**: High `robin_dos_connectionlimit_rejection_total` with legitimate clients

**Solution**: Increase `maxConnectionsPerIp` or `maxConnectionsPerWindow`

### Memory Growth

**Symptom**: ConnectionTracker memory increasing over time

**Solution**: Verify cleanup scheduler is running, check for IP tracking leaks

### False Positive Tarpitting

**Symptom**: Legitimate bulk mailers slowed down (`robin_dos_tarpit_total` rising), or closed with 421 while the
listener is under stress

**Solution**: Increase `maxCommandsPerMinute`, or add listener capacity so it is less often under stress

## References

- RFC 5321 - Simple Mail Transfer Protocol
- OWASP - DoS Prevention Cheat Sheet
- Robin MTA Documentation: `doc/user/server.md`

## Conclusion

The implemented DoS protections provide multiple layers of defense against common SMTP attacks while maintaining minimal performance impact.
The modular design allows fine-tuning per deployment requirements, and comprehensive metrics enable proactive monitoring and response to attacks.
