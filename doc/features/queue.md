Queue Persistence
=================

Robin supports multiple queue persistence backends for storing messages that could not be relayed. The queue backend is configured in `cfg/queue.json5`.

Durable relay payloads do not store SMTP submission credentials, arbitrary magic
variables, or saved query results. Older payloads discard that state when read.
An outbound MX connection starts with fresh AUTH/TLS state and uses the server
hostname for EHLO; inbound client credentials are never offered to recipient MXs.
Scripted SMTP client sessions used directly by the testing framework are not
affected. Do not configure durable relay authentication by copying a submitting
client's username/password into a queue session.

Outbound MX jobs use the `mx` queue protocol and retain one recipient domain per
job before performing DNS. Each delivery attempt resolves current MX records and
per-host TLS policy. NXDOMAIN and Null MX are permanent failures; resolver outages
defer delivery without dropping recipients or falling back to the domain's A
record. A/AAAA implicit MX fallback applies only to a successful no-MX lookup.
Each queue job owns its spool-file name, so one completed fanout destination cannot
delete another destination's pending message.

SMTP delivery is confirmed only by a successful final DATA or BDAT LAST response.
Recipients accepted at RCPT are retained when DATA fails or its result is unknown.
Delivery status notifications go to the original reverse path with `MAIL FROM:<>`;
null reverse paths never generate another notification. Failure to persist a
notification leaves the original queue mutation uncommitted.

Delivery failures are evaluated per original envelope and recipient. A repeated
target in another envelope retains that envelope's reverse path and diagnostic;
a null sender in one envelope does not suppress another sender's notification.
Each envelope gets one notification, listing every recipient of it that failed
at once, each with its own status and diagnostic (RFC 3464), not one per
recipient.
Within SMTP/MX and LMTP queue attempts, permanent 5xx recipients leave retry state together with
their persisted DSN enqueue in the same queue mutation batch. Confirmed deliveries
are removed separately; temporary 4xx and unconfirmed DATA recipients retain the
original retry content. Explicitly disabled notifications and null reverse paths
still suppress DSNs. A server that refuses the session before MAIL, by a 5xx greeting or a 5xx reply to
EHLO, STARTTLS or AUTH, refuses itself, not the message: the next MX host is tried and,
with none left, the message is deferred like after a connection error, and only bounces
once its retries or age run out. A 5xx reply to MAIL, RCPT or DATA is
final and no other host is tried, and so is a domain that does not exist or accepts no mail
(null MX). If preparing any notification fails, already-prepared
notification files are cleaned and no queue mutation is returned.
When delivery of an item has ended, by permanent failures, retries or age, but
a notification cannot be prepared, as when the store cannot be written, the
prepared ones are queued and the item keeps only the recipients still owed one.
It is not delivered again: each later claim only prepares those notifications,
waiting between tries as the retry schedule does. The item keeps why each of
those recipients failed, so each notification gives its own recipient's reason,
also once the item is past its maximum age.

LMTP RCPT admission is not final mailbox delivery. DATA and BDAT LAST read one
final reply for each admitted recipient, including replies after a rejection.
Unanswered replies remain unknown failures; a truncated connection is not returned
to the pool. Confirmed partial delivery stops whole-envelope inline retries, and
both legacy and managed inline LMTP failure handling exclude confirmed recipients.
Managed inline bounce diagnostics follow each recipient's own final response.
Scripted clients without an LMTP final ledger retain explicit aggregate-confirmation
compatibility; live LMTP clients record final statuses separately.

These queue batch guarantees are not an atomic transaction with a remote SMTP/LMTP
server or across different storage backends. A crash or persistence failure after
remote acceptance can still lead to a duplicate retry. Alias-expanded queue targets
also do not yet retain distinct original RCPT/ORCPT metadata for DSNs.

### Destination concurrency

`queue.maxConcurrentPerDestination` defaults to `0` (off). Set it explicitly,
for example to `2`, to bound queued/running delivery work per process and
destination without making workers wait for a semaphore. MX jobs use their
canonical recipient domain as the key, not resolved IP addresses. Explicit
SMTP/LMTP jobs reserve all configured fallback host/port endpoints atomically;
shared fallback endpoints therefore share a budget. Local LDA, Stalwart-direct and S3
jobs are grouped by transport, and unresolved legacy jobs by protocol.

Saturated claims return to durable READY scheduling after
`queue.destinationDeferSeconds` (default `5`, positive integer). Each time an
item is deferred in a row it waits twice as long as the last time, up to 300
seconds (or `destinationDeferSeconds` if longer), less up to half at random,
until it is admitted; so a large backlog for a destination that stays
saturated, or does not reply, is not claimed and put back every few seconds,
while items newly deferred, as the rest of a claim batch for a destination busy
only a moment, wait the shortest wait. An item whose next wait would reach its
maximum age waits the shortest wait, so it is tried as often before it expires. A deferral writes only when the item is next due and
its last error, not its payload. This is not a
delivery failure: recipient state, retry counts, and original persisted queue
creation time are unchanged. Deferral never extends an enabled maximum queue
age; already-expired jobs bypass destination leases to produce terminal DSNs
(or suppress bounce-on-bounce), without another network attempt. Worker
exceptions and executor rejection release destination leases. The active map
retains only destinations with admitted work.

With distributed rate limiting enabled (`distributed-rate.json5`), every node
sharing its Redis shares each destination's limit: a delivery holds a slot in
Redis that its node renews, and a stopped node's slots are freed after
`leaseSeconds` (default `60`). While that Redis cannot be reached, each node
falls back to its own limit, see [DoS protection](dos-protection.md#sharing-limits-between-nodes).
Deliveries a node started meanwhile hold no slot in Redis, so once it is back
they still count against the limit on that node until they end.
Without it, limits are process-local.

### Destinations that do not answer

Whatever `maxConcurrentPerDestination` is set to, a destination whose last
delivery got no reply from its server, not even its greeting, such as a
connection or greeting timeout, is treated as not responding. A connection
error after the server replied, such as a reset while sending a large message,
does not count, and neither does a failure before reaching any server, such
as on DNS. Each node then tries it with one delivery at a time, and every other
attempt is suspended without being tried: it fails with
`451 4.4.1 Destination not responding: <last error>` and follows its retry
schedule, maximum age and bounce as if it had been tried. A delivery that gets
any reply, accepted or not, ends this. So a destination that is down holds one
worker per node instead of all of them, and mail to other destinations keeps
flowing. Suspended attempts are counted in
`robin_queue_delivery_suspended_total`, and the node logs a warning when a
destination stops responding and when it responds again.

MX destinations are also grouped by mail provider: the registrable domain of the
MX host that answered their last delivery, such as `outlook.com` for every domain
hosted by Microsoft 365 or `google.com` for Google Workspace. Once deliveries to
two of a provider's domains got no reply within a minute of each other, from
addresses that answered for that provider before, with none of its domains
replying since, the provider is not responding: each node tries it
with one delivery at a time, for whichever of its domains, and suspends attempts
to all its other domains as above, until one of those deliveries gets a reply,
however long each takes. So a provider that is down holds one worker
per node however many domains it hosts, while one customer's dead server at a
hosting provider fails only that customer's domain, and dead servers of
unrelated customers, whose retries rarely fail within the same minute, rarely
fail the hosting provider. Each node learns a domain's provider from its own
deliveries to it, remembering up to 100,000 domains and server addresses, so a
domain it has not delivered to yet is tried once before it is grouped. Only a
server that answered counts: a domain whose MX names a provider's host that
takes no mail, such as its web server, fails only itself, so whoever owns a
domain cannot have a provider's other domains suspended.

A destination that just went down cannot hold every worker before its first
delivery has failed either. Deliveries started over a second after a
destination's last reply, a greeting to one still running included, wait on it
until it replies again, and at most `queue.maxSilentDestinationShare` of
`workerThreads` (default `0.5`, at least one worker; `1` removes the bound) may
wait on one destination, counting a provider's domains together once known.
Attempts past that are deferred like saturated ones, without a delivery attempt
or a retry. A destination that keeps answering, such as a single relay host or
smarthost, is not bounded, and neither are LMTP, Dovecot LDA, Stalwart and S3
deliveries, which do not report their server's replies as they come. Slow deliveries that got their greeting, such as
large messages, do not wait on it, so they neither hold it back nor keep it
unbounded once it stops answering. After a quiet spell, a burst to it larger
than the share waits up to `destinationDeferSeconds` for its first greeting.

Limits are not per-IP Internet-MX limits across unrelated domains. They do not add destination-aware database claiming: saturated
rows are claimed then rescheduled. Large-backlog fairness and database throughput
require measured production-scale acceptance, not just these bounded regressions.
Queue-service settings require a service/process restart; no live production
threshold is enabled by the source example.

### Claims

A worker claims an item for `queue.claimTimeoutSeconds` (default `300`). While
the delivery runs, and until its outcome is committed, the node extends the
claim whenever less than half of that time is left, so a long delivery keeps
its claim. Housekeeping returns claims
that were not extended in time to READY, such as those of a node that stopped,
and the item can then be claimed again. Claims are checked once a second, so
keep the timeout well above a few seconds; a node that stalls for longer than
the timeout can still lose its claim, and the item can then be delivered twice.
A delivery still running `queue.maxDeliverySeconds` (default `3600`) after it
began is treated as hung: its claim is no longer extended, so once it expires
another worker can deliver the item. An SMTP or MX delivery's connection is
closed then, and its attempt fails with `101 Delivery time limit reached`, so a
server that answers a byte at a time, or stops reading the message, does not
hold the worker either; no further MX is tried. A server that takes none of the
message for as long as the connection's read timeout has its connection closed
before that, and the attempt fails. If it was trying a destination that does
not answer, it is treated as failed, and the next attempt to that destination
tries it instead of being suspended. A delivery still waiting that long for a
free worker, as when the workers hang, is not started, and its claim is left to
expire the same way. Nor is one whose claim was lost while it waited, as the
item may already be claimed again.

An item whose stored payload cannot be read, as when it is corrupt, was
written by a newer Robin, or holds classes other than Robin's own and the JDK's
values and collections, as one written to a shared database by someone other
than Robin may, is not delivered: a claim hands it back and sets it
aside for 15 minutes, with the reason as its last error, so it does not hold up
the items due with it. It stays listed, so an administrator can delete it, and
a node that can read it, such as one upgraded, delivers it. MapDB cannot delete
an item it cannot read: the API reports it under `unreadable`, and the queue file
has to be rebuilt. With Redis, so is
an item whose payload is gone, or whose queue fields, such as its retry count,
were changed to values that do not parse; it is listed with the fields that can
be read. With MapDB,
an item that cannot be read is listed by its UID and creation time, and so are
the items stored beside it in the file, which cannot be read either. Claims
leave these items out, without failing the others, and skip them until the node
restarts. A node whose startup check of the file reads one fails to start, asking
for the queue file to be rebuilt.

When a node stops, it first stops accepting SMTP connections and waits up to
`smtpShutdownGraceSeconds` (default `10`, in `server.json5`) for the sessions
already open, so mail they are sending is still queued; it then closes the
sessions still open, whose clients send their unfinished messages again later.
Meanwhile it claims nothing more, starts none of the deliveries still waiting
for a free worker, whose claims it releases at once, and waits up to
`queue.shutdownGraceSeconds` (default `5`) for running deliveries, committing
their outcomes; it closes the queue once both waits are over. It releases the
claims of deliveries still running, so
those items are retried at once, by the restarted node or by another one,
instead of after the claim timeout. Such a delivery may still have reached its
recipient, so its item can be delivered twice. Keep both graces, plus a few
seconds to commit outcomes, within the time the service manager allows before
it kills the process, set for a container by `stop_grace_period`. The suite
gives Robin 20 seconds, and 60 with a 30-second grace in production.

A retry or dead-letter outcome is committed only while the item is still
claimed under the claim the worker took. When that claim has expired, or the
item is gone, the late outcome is discarded and logged: the item is left as it
is, no notifications from that outcome are queued, and its message files are
kept for the next attempt. A successful delivery is committed whatever the
claim, so the delivered message is removed even if another worker has claimed
it since. An administrator bounce claims the item the same way; a bounce whose
claim expired before it was committed reports the item as not ready.

Outcomes are committed in batches. After three failed commits in a row, they
are committed one at a time, so an outcome the database refuses does not hold
back the others. An outcome refused alone three times or more, over a minute, while the database
takes other writes, the other outcomes or, for an outcome with none beside it,
an extension of its claim, is set aside: it is logged as an error and counted
as discarded, and its item is delivered again once its claim expires. Nothing
is set aside while the database takes no write, as while it is down or
read-only. The claim of an outcome waiting to be
committed is not extended past `queue.maxDeliverySeconds` after its delivery
began.

## Supported Backends

### MapDB (Default for Production)
MapDB is a lightweight, file-based embedded database. It is the default backend and requires no external dependencies.

**Configuration:**
```json5
{
  diskSafety: {
    enabled: true,
    minUsableBytes: 1073741824
  },
  queueMapDB: {
    enabled: true,
    queueFile: "/usr/local/robin/relayQueue.db",
    concurrencyScale: 32,
    validateOnStartup: true,
    maxValidationEntries: 100
  }
}
```

### Redis
Redis provides high-performance in-memory queue persistence with optional disk persistence. Fully compatible with AWS Elasticache for Redis and standard Redis instances. Each item is a hash of its queue fields and a string holding its payload, under the queue key; sorted sets index the items by creation time, by when they are next due, by when their claim expires, and the dead ones, and Lua scripts change an item and its indexes together.

**Configuration:**
```json5
{
  queueRedis: {
    enabled: true,
    host: "localhost",
    port: 6379,
    queueKey: "robin:queue"
  }
}
```

**Compatibility:**
- Works with standard Redis (version 5.0+), directly or through Redis Sentinel
- Connects with a password or an ACL user, and over TLS (see [Redis Options](#redis-options))
- Compatible with AWS Elasticache for Redis
- Compatible with Azure Cache for Redis

Redis replicates to its replicas asynchronously, so when Sentinel fails over, the queue changes the old
master had not yet passed on are lost: a message accepted just before is not delivered, and one delivered
just before may be delivered again. Redis's `min-replicas-to-write` and `min-replicas-max-lag` narrow that
window; a SQL queue on a synchronously replicated database closes it.

### MariaDB
MariaDB provides a robust SQL-based queue with transaction support and LONGBLOB storage for serialized objects.
Nodes read the due rows without locking them and then claim them by key at READ COMMITTED, so one
node's claim locks no other node's rows and does not hold back new ones. A server whose binary log
uses `binlog_format=STATEMENT` refuses writes at READ COMMITTED, so keep it at `MIXED`, MariaDB's
default, or `ROW`: otherwise nodes warn once and claim at the connection's own isolation level, where
one node's claim may wait on another's.

MariaDB Connector/J 4 defaults to `sslMode=verify-full`. When upgrading from
Connector/J 3, ensure the database supports TLS and its certificate is trusted
and matches the hostname in `jdbcUrl`. For an isolated development database
without TLS, explicitly append `?sslMode=disable` to the URL; do not use this
setting for production connections.

**Configuration:**
```json5
{
  queueMariaDB: {
    enabled: true,
    jdbcUrl: "jdbc:mariadb://localhost:3306/robin",
    username: "robin",
    password: "",
    tableName: "queue"
  }
}
```

**Database Setup:**
The queue table will be automatically created on initialization with the following structure:
```sql
CREATE TABLE IF NOT EXISTS queue (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  queue_uid VARCHAR(191) NOT NULL UNIQUE,
  state VARCHAR(16) NOT NULL,
  next_attempt_at BIGINT NOT NULL,
  claimed_until BIGINT NOT NULL DEFAULT 0,
  claim_owner VARCHAR(255) NULL,
  owner_node VARCHAR(255) NULL,
  created_epoch BIGINT NOT NULL,
  updated_epoch BIGINT NOT NULL,
  retry_count INT NOT NULL DEFAULT 0,
  protocol VARCHAR(64) NULL,
  session_uid VARCHAR(255) NULL,
  last_error TEXT NULL,
  data LONGBLOB NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

A table created before Robin declared utf8mb4 has its database's default
character set, such as latin1. Robin then stores the characters of an error
text that the column does not hold, such as those of a non-English reply, as
`?`, and logs a warning at startup. To keep them, convert the table during a
quiet period: `ALTER TABLE queue CONVERT TO CHARACTER SET utf8mb4`.

### PostgreSQL
PostgreSQL provides enterprise-grade queue persistence with ACID compliance and BYTEA storage for serialized objects.

**Configuration:**
```json5
{
  queuePgSQL: {
    enabled: true,
    jdbcUrl: "jdbc:postgresql://localhost:5432/robin",
    username: "robin",
    password: "",
    tableName: "queue"
  }
}
```

**Database Setup:**
The queue table will be automatically created on initialization with the following structure:
```sql
CREATE TABLE IF NOT EXISTS queue (
  id BIGSERIAL PRIMARY KEY,
  queue_uid VARCHAR(191) NOT NULL UNIQUE,
  state VARCHAR(16) NOT NULL,
  next_attempt_at BIGINT NOT NULL,
  claimed_until BIGINT NOT NULL DEFAULT 0,
  claim_owner VARCHAR(255) NULL,
  owner_node VARCHAR(255) NULL,
  created_epoch BIGINT NOT NULL,
  updated_epoch BIGINT NOT NULL,
  retry_count INTEGER NOT NULL DEFAULT 0,
  protocol VARCHAR(64) NULL,
  session_uid VARCHAR(255) NULL,
  last_error TEXT NULL,
  data BYTEA NOT NULL
);
```

### SQL startup and upgrades

Robin creates a queue table only when it is absent, then checks that all
runtime columns can be queried before starting workers or mail listeners.
An incompatible legacy table stops startup with an explicit migration error.
Robin does not rename, replace or drop it, even when it appears empty.
Connectivity and inspection-permission errors also stop startup.

Before an upgrade, stop queue writers and back up the database and referenced
message files together. If startup reports a legacy schema, preserve that
backup and explicitly migrate or drain pending messages using a compatible
Robin version before retrying. Adding empty scheduling columns or pointing at
a new table is not a migration of pending mail. Serialized payload
compatibility must also be verified for the specific versions involved.
Do not delete the old table or data directory to get the server started.

A table created before node ownership gets a nullable `owner_node` column at
startup. Existing rows keep a null owner. If the database user cannot alter the
table, startup stops and asks for the column to be added.

Startup schema changes wait at most 10 seconds for each lock on the table, as a
change waiting for one holds back the queries of every node sharing it. When
other nodes keep the table busy that long, startup fails and is tried again,
for example by the container restarting. PostgreSQL builds missing indexes
concurrently, without blocking writes; a build that gives up is logged, and its
index is dropped and built again at the next start.

A node builds the indexes its table is missing before it serves, as its claims
read the queue through them, and logs each build as it starts and when it is
done. On a large table, as when an upgrade adds an index, a build can take
minutes: allow for it in the health check and in the time the service manager
gives the node to start, as a node stopped during a build starts it over at its
next start. To start without waiting, build the indexes before upgrading, with
the queue table's name in place of `queue`; startup then finds them. A name
longer than the database takes, 63 characters on PostgreSQL and 64 on MariaDB,
keeps as much of the table's name as fits, then a hash of the whole name: take
it from the startup log, which names each index it builds. Indexes an earlier
version made for a table with so long a name, under names the database cut
short, are not removed: the new ones are built beside them, so drop the old ones
once the node has started.

```sql
-- PostgreSQL
CREATE INDEX CONCURRENTLY IF NOT EXISTS queue_owner_due_idx ON queue (owner_node, state, next_attempt_at, created_epoch);
CREATE INDEX CONCURRENTLY IF NOT EXISTS queue_unowned_due_idx ON queue (state, next_attempt_at, created_epoch) WHERE owner_node IS NULL;
CREATE INDEX CONCURRENTLY IF NOT EXISTS queue_owner_created_idx ON queue (owner_node, created_epoch, queue_uid);
-- MariaDB
CREATE INDEX IF NOT EXISTS queue_owner_due_idx ON queue (owner_node, state, next_attempt_at, created_epoch);
CREATE INDEX IF NOT EXISTS queue_owner_created_idx ON queue (owner_node, created_epoch, queue_uid);
```

### InMemory (Default for Tests)
An in-memory queue database is used when all persistence backends are disabled. This is the default for test environments and provides no persistence across restarts.

**Configuration:**
```json5
{
  queueMapDB: { enabled: false },
  queueMariaDB: { enabled: false },
  queuePgSQL: { enabled: false }
}
```

## Running several nodes

Queued message bodies are files in each node's `storage.path`, so only the node
that accepted a message can deliver it. MapDB and the in-memory queue belong to
one process. To give each node its own Redis queue, give each a different
`queueRedis.queueKey`.

Several nodes can share one MariaDB or PostgreSQL queue table when each has a
different, fixed node ID: the `ROBIN_NODE_ID` environment variable, or
`queue.nodeId`, which wins when set. `ROBIN_NODE_ID` also names the node in the
configuration store, so one variable per node is enough. [Adding a Robin node](../developer/suite-operations.md#adding-a-robin-node)
walks through it for the suite:

- Rows a node creates, including notifications, record its ID in `owner_node`.
- A node claims, and releases expired claims on, only its own rows and rows with
  no owner. Its claims read only those rows' indexes, so a node with a large
  backlog, as one overloaded, down or retired, does not slow the claims of the
  others.
- A node without `nodeId` uses only rows with no owner, which keeps single-node
  installations unchanged. It logs a warning when other nodes own rows of its
  table, as any node may claim the rows it queues though their message files are
  only on it. It checks at startup and again during housekeeping, as nodes
  starting together on a new table own no rows yet.

Rows with no owner were created before node ownership or by a node without an
ID, and any node may claim them. Nodes running a release without node ownership
ignore `owner_node` and claim every row, so upgrade every node before giving
any of them a node ID, through `ROBIN_NODE_ID` or `nodeId`. Before adding a
second node, give the existing rows to the node that holds their files, once it
has its node ID:

```bash
curl -s -X POST -H "Content-Type: application/json" \
  -d '{"unowned":true}' http://mta-1:8090/client/queue/adopt
```

A node's rows wait for that node. Its expired claims are released only when it
runs again, so keep its `nodeId` and storage across restarts and container
replacements. At startup and every 5 minutes during housekeeping, each node
warns when other nodes' rows have waited over 15 minutes past their due time, or
their expired claim, while those nodes hold no live claim, and names them: rows
left by a node
whose ID changed, or that was retired without handing them over, wait until a
node adopts them as below. Nothing adopts them on its own, as only the node
holding their message files can take them. To retire a node, drain its queue
first, or hand its rows to another node:

1. Stop the retired node, so it holds no live claims.
2. Copy its `<storage.path>/queue/` folder to the same path on the receiving
   node; rows record their files' full paths.
3. Ask the receiving node what it would take, then take it:

```bash
curl -s -X POST -H "Content-Type: application/json" \
  -d '{"fromNode":"mta-1","dryRun":true}' http://mta-2:8090/client/queue/adopt
curl -s -X POST -H "Content-Type: application/json" \
  -d '{"fromNode":"mta-1"}' http://mta-2:8090/client/queue/adopt
```

The receiving node goes through the rows a page at a time, each page following
on from the last, so the time it takes grows with the rows it takes, not with
their square. It takes only rows whose files it holds, dead rows included, and
releases the expired claims of those it takes. Rows still claimed under a live
claim are listed under `notReady`, and rows whose files are missing under
`missingFiles`; both stay with the retired node until they can be taken. A
request that fails part way leaves the rows taken so far with the receiving
node; run it again to take the rest.

Administrator retry and delete act on any row, through whichever node receives
the request. A bounce reads the original message, so a node bounces only its own
rows and rows with no owner; it lists other nodes' rows under `otherNode` with
their owner, to be bounced through that node. `GET /client/queue/info` reports
a node's ID, `GET /client/queue/list?node=<id>` lists a node's rows, and
`GET /client/queue/list?unowned=true` the rows no node owns; both list ready and
claimed rows unless `state=READY,CLAIMED,DEAD` asks for dead rows too.

### Queue ID

Every queue has an ID, reported alike by every node using it, so an
administration tool can tell the nodes sharing a queue from nodes running their
own: `GET /client/queue/info` returns it as `queueId`, and the
`robin_queue_info{queue}` gauge carries it next to the queue's rows.

- MariaDB and PostgreSQL keep it in a `<tableName>_info` table, which Robin
  creates next to the queue table the first time it is asked for the ID. Nodes
  starting together store one ID between them. Its name is shortened as the
  index names are, when it would be too long.
- Redis keeps it under `<queueKey>:id`, and MapDB in its queue file.
- The in-memory queue gets a new ID each time it starts.

A database user that cannot create the table still starts Robin, which then
logs a warning and reports no ID. Create the table for it, with the queue
table's name:

```sql
CREATE TABLE robin_queue_info (name VARCHAR(64) NOT NULL PRIMARY KEY, value VARCHAR(255) NOT NULL);
```

and grant the user `SELECT` and `INSERT` on it. A database restored from another
queue's backup keeps that queue's ID; delete its `queue_id` row to give it a new
one, which every node reads at its next housekeeping.

### Queue metrics

Each node publishes these on `/metrics/prometheus` and to Graphite:

| Metric | Meaning |
|--------|---------|
| `robin_queue_rows{node,state}` | Rows by owning node and state (`ready`, `claimed`, `dead`), counted every 5 minutes during housekeeping across every node sharing the queue; rows no node owns have `node="none"`. A node left with no rows is shown at `0` once, then removed. |
| `robin_queue_info{queue}` | `1`, tagged with the [ID](#queue-id) of the queue the node uses, read every 5 minutes during housekeeping. Nodes reporting the same ID share a queue. |
| `robin_queue_outcome_discarded_total` | Delivery outcomes not applied because their claim expired or the item was set aside. |
| `robin_queue_claim_lost_total` | Claims that expired while their item was being delivered; the item may be delivered twice. |
| `robin_queue_delivery_overdue_total` | Deliveries still running after `maxDeliverySeconds`, whose claim is no longer extended. |
| `robin_queue_delivery_suspended_total` | Delivery attempts not tried because their destination was not responding. |
| `robin_queue_claim_renewal_error_total` | Claim extensions the backend failed. |
| `robin_queue_claim_released_total` | Expired claims released by housekeeping, and claims a stopping node released. |

Every node sharing a table reports the same rows, so aggregate them with `max`
over the nodes reporting one queue ID, not `sum`. Rows owned by a node that no longer runs show which rows to adopt.
Backends that do not record owners report every row under `node="none"`.

## Upgrading

Upgrading from an earlier release changes how the queue behaves even when `queue.json5` is
left alone:

- **Retry schedule.** Unset `retry` options take new defaults. Earlier releases retried 30
  times (`relay.maxRetryCount` 30, Dovecot LDA 10), first after 1 minute, each wait 1.2
  times the last up to 4 hours, without jitter or an age limit. Now mail is retried after 5,
  10, 20 and 40 minutes, then hourly, each wait spread by 20%, and given up once five days
  old (`retry.maxAgeSeconds: 432000`), with 168 retries so age, not the count, ends it; the
  `maxRetryCount` options follow `retry.totalRetries` unless set. Items already queued keep
  the count they were queued with, but the age limit applies to them: mail older than five
  days expires at its next attempt, with a notification to its sender. To keep the old
  schedule, set it under `retry` (`maxAgeSeconds: 0` for no age limit), as described in
  [Retry Configuration](#retry-configuration).
- **Queue file sweep.** The hourly removal of queue files no item refers to is off unless
  `fileSweep: true` is set; each node logs at startup whether it is on and which folder it
  sweeps. Enable it only once the queue is the only one keeping files in that folder, see
  [Queue Unavailable](#queue-unavailable).
- **Longest delivery.** `maxDeliverySeconds` (default `3600`) must be above 0: a node with 0
  or less fails to start, and a reload with it is refused. It bounds how long a delivery's
  claim is extended, see [Claims](#claims).
- **Index builds.** A MariaDB or PostgreSQL node builds the indexes its table is missing
  before it serves, which takes a while on a large table; build them beforehand to start at
  once, see [SQL startup and upgrades](#sql-startup-and-upgrades).
- **Node IDs.** Upgrade every node sharing a table before giving any of them a node ID, see
  [Running several nodes](#running-several-nodes).
- **Dead item retention.** Hourly housekeeping removes dead items, and their queue files,
  `deadRetentionDays` after they died. Left unset it keeps them forever, as earlier releases
  did, so an upgrade removes nothing; the shipped `queue.json5` sets 30 days. Before setting
  it, export or retry any dead items older than that you want to keep: removal cannot be
  undone. See [Queue Unavailable](#queue-unavailable).

## Backend Selection Priority

The queue backend is selected based on which backend is enabled, in the following priority order:

1. **MapDB** - if `queueMapDB.enabled` is `true` (default for production)
2. **Redis** - if `queueRedis.enabled` is `true` (and MapDB is disabled)
3. **MariaDB** - if `queueMariaDB.enabled` is `true` (and MapDB and Redis are disabled)
4. **PostgreSQL** - if `queuePgSQL.enabled` is `true` (and MapDB, Redis, and MariaDB are disabled)
5. **InMemory** - fallback when all backends are disabled (default for tests)

**Note:** Only one backend should be enabled at a time. If multiple backends are enabled, the selection follows the priority order above.

## Configuration Options

All backends share these common queue configuration options in `queue.json5`:

| Option | Type | Default | Description |
|--------|------|---------|-------------|
| `startDelaySeconds` | Integer | 10 | Initial delay before the continuous dispatcher starts |
| `housekeepingIntervalSeconds` | Integer | 30 | Maintenance interval; not the delivery polling interval |
| `maxClaimBatch` | Integer | 10 | Maximum messages claimed in one batch |
| `workerThreads` | Integer | Derived from claim batch, bounded 2-8 | Delivery worker budget |
| `maxInFlight` | Integer | Worker count | Maximum outstanding claimed jobs |
| `claimTimeoutSeconds` | Integer | 300 | How long a worker's claim lasts unless extended; claims are extended while deliveries run |
| `maxDeliverySeconds` | Integer | 3600 | How long a delivery's claim is extended; a longer delivery is treated as hung, and a destination it held is tried again. Must be above 0: a lower value fails startup and reloads |
| `shutdownGraceSeconds` | Integer | 5 | How long a stopping node waits for running deliveries before releasing their claims |
| `nodeId` | String | empty | Stable node name for a MariaDB or PostgreSQL queue table shared by several nodes; empty takes the `ROBIN_NODE_ID` environment variable. Other backends ignore a `nodeId` set here and log a warning at startup |

The old `queueInitialDelay`, `queueInterval`, and `maxDequeuePerTick` names do not
configure the continuous dispatcher. Use the canonical keys above.

### Disk Safety

Robin checks available disk space before MapDB startup, during queue housekeeping, and before accepting message data into durable storage. When usable space is below the configured threshold, SMTP DATA receives a temporary `451` so senders retry instead of Robin accepting mail it cannot safely persist. Housekeeping still releases expired claims meanwhile, as delivering their items frees space.

| Option | Type | Default | Description |
|--------|------|---------|-------------|
| `diskSafety.enabled` | Boolean | `true` | Enable disk-space checks for message storage and MapDB queue paths |
| `diskSafety.minUsableBytes` | Integer | `1073741824` | Minimum usable bytes required before accepting durable writes |
| `fileSweep` | Boolean | `false` | Hourly removal of queue folder files that no queue item refers to, a day after they were written |
| `deadRetentionDays` | Integer | `0` (shipped `30`) | Days a dead item and its queue files are kept before housekeeping removes them; `0` or unset keeps them forever |

### Queue Unavailable

A received message is queued before Robin replies to DATA. If the queue does not take it, for example while its database is down, SMTP DATA receives a temporary `451` so the sender retries. The wait is bounded by the SQL backends' `connectionTimeoutMillis` and `socketTimeoutSeconds`.

While the queue fails, as while its database is down or read-only, the dispatcher tries it again after
waits that double after each failure, from `dispatchIdleMaxMillis` up to 5 seconds, and logs the stack
trace of the first failure only, so an outage does not fill the log.

When the queue could not be reached at all, the queue files written for the message are deleted. When the database stopped answering after it received the item, it may still apply it once it recovers, so the files are kept and the item is delivered; the sender's retry may then deliver the message twice, but it is never lost. When a message needs several queue items, as when it goes to more than one domain, they are queued in one write: the queue takes all of them or none.

Bots act on a message only once the queue took it. A copy already saved to a local mailbox through Dovecot or Stalwart, such as the Sent folder copy of outbound mail, is not undone, and nor are the retries queued for mailboxes that did not take it: local mailboxes are saved to before the message is queued, after its scans, and a mailbox delivery cannot be taken back. The sender's retry then saves that copy again; a duplicate is preferred to losing the part that was not queued.

Files kept for an item the database never applied would stay on disk. With `fileSweep: true`, each hour the queue removes the files in `<storage.path>/queue/` that no queue item refers to, once a day has passed since they were written or linked; younger files may belong to an item still being added. An item in any state, owned by any node, keeps its files, and nothing is removed while the queue cannot say which items exist, nor while it holds no items waiting for delivery: a new, replaced or wrongly configured queue database holds none either. This also removes the files of an item an administrator deleted through another node, and the temporary files of DKIM signing that a stopped node left behind.

The sweep is off by default, as it would remove the files of any other queue keeping files in the same storage path: another node's or deployment's queue sharing the path, or the queue used before the queue backend was changed, whose items the new queue does not know. Enable it once this node's queue is the only one keeping files in `<storage.path>/queue/`, and after the items of a previous backend were delivered or moved. Each node logs at startup whether the sweep is on and which folder it sweeps. The suite enables it, as each of its nodes keeps its own store and one queue.

Dead items, whose delivery failed for good, stay listed for an administrator to retry or delete for `deadRetentionDays` after they died (the shipped configuration sets `30`). Then hourly housekeeping removes them and their files in `<storage.path>/queue/`, at most 25,000 an hour, so mail that could not be delivered does not fill the queue database and storage for good. Unset or `0` keeps them forever, as earlier releases did. A SQL queue shared by nodes has each node remove only the rows it may deliver, whose files are on its disk. An item retried meanwhile is kept, and a retry arriving after its item was removed does not bring it back. The files of an item whose stored payload cannot be read are found by its UID.

### Retry Configuration

Retry backoff configuration controls how the wait time between relay attempts grows. Uses geometric progression backoff.

[RFC 5321 section 4.5.4.1](https://www.rfc-editor.org/rfc/rfc5321#section-4.5.4.1) asks for
retries at least 30 minutes apart, while noting that variable strategies do better, and for mail to
be given up after at least four to five days. The defaults keep the five days and retry hourly,
but retry sooner at first, after 5, 10, 20 and 40 minutes, as common MTAs do, so short outages and
greylisting cost little delay.

| Option | Type | Default | Description |
|--------|------|---------|-------------|
| `retry.totalRetries` | Integer | 168 | Total number of retries before permanent failure |
| `retry.firstWaitMinutes` | Integer | 5 | Initial wait time in minutes for the first retry |
| `retry.growthFactor` | Double | 2.0 | Growth factor for exponential backoff (multiplier per retry) |
| `retry.maxWaitSeconds` | Integer | 3600 | Positive upper bound on the final retry wait |
| `retry.jitterFraction` | Double | 0.2 | Symmetric randomized fraction, at least zero and less than one |
| `retry.maxAgeSeconds` | Integer | 432000 | Maximum durable queue age (five days); zero leaves only the retry counts |
| `relay.maxRetryCount` | Integer | `retry.totalRetries` | Retries of each outbound relay item, in `relay.json5`; recorded when mail is queued |
| `relay.maxMxCandidates` | Integer | 16 | Most MX hosts looked up, in order of preference, and most addresses tried, for one delivery to a domain, in `relay.json5`. Hosts past it are never tried, and 0 or less stops MX delivery |
| `dovecot.maxRetryCount` | Integer | `retry.totalRetries` | Retries of mail queued for Dovecot LDA delivery, in `dovecot.json5`; recorded when mail is queued |
| `stalwart.maxRetryCount` | Integer | `retry.totalRetries` | Retries of mail queued for Stalwart delivery, in `stalwart.json5`; recorded when mail is queued |
| `s3.maxRetryCount` | Integer | 30 | Retries of messages queued for [S3 storage](s3.md), in `s3.json5`; recorded when a message is queued |

**Formula:** `wait_seconds = firstWaitMinutes * 60 * (growthFactor ^ (retryCount - 1))`,
calculated at second precision. The base is capped, jittered uniformly within
`1 +/- jitterFraction`, then capped again and rounded to at least one second.

**Example wait times** (with default configuration, before jitter):
- Retry 1: 5 minutes
- Retry 2: 10 minutes
- Retry 3: 20 minutes
- Retry 4: 40 minutes
- Retry 5 and later: 1 hour

Mail is given up by whichever comes first: `retry.maxAgeSeconds`, `retry.totalRetries`
or the item's `relay.maxRetryCount`. Keep `retry.totalRetries` above what the age
allows, as the default does (168 retries are about a week of hourly retries, more
than five days even at the shortest jittered waits), so mail is given up at its
age and a long outage does not use the count up first; `relay.maxRetryCount`
follows it unless set, and if set, must be as high. Attempts suspended while a
destination does not answer count as retries too. `relay.maxRetryCount` is
recorded with each item when it is queued, so items queued under an older value
keep it. `dovecot.maxRetryCount` and `stalwart.maxRetryCount` take its place for
mail queued for Dovecot LDA and Stalwart delivery, and follow
`retry.totalRetries` the same way.

Age is measured from the queue's persisted creation timestamp across retries
and restarts. A job at or beyond its limit expires before another network attempt,
with status `5.4.7`, and its final retry is clamped to that boundary.
Count exhaustion never schedules a zero-delay retry. Expiry notifications use
the original reverse path and are suppressed for null senders. Dead jobs remain
available for operator inspection; manually retrying an expired job does not
reset its original age.

A job whose message files are not on disk, as after its queue records were
restored without the node's storage, is not tried: no server is reached, the
attempt fails with `451 4.3.0 Message file is missing` and the node logs an
error naming the files. It follows its retry schedule, maximum age and bounce
as if it had been tried, so it is delivered once the files are back, and can be
bounced or deleted before then.

## Backend-Specific Options

### MapDB Options
| Option | Type | Default | Description |
|--------|------|---------|-------------|
| `queueMapDB.enabled` | Boolean | `true` | Enable MapDB backend |
| `queueMapDB.queueFile` | String | `/usr/local/robin/relayQueue.db` | File path for MapDB backend |
| `queueMapDB.concurrencyScale` | Integer | 32 | MapDB-specific concurrency configuration |
| `queueMapDB.validateOnStartup` | Boolean | `true` | Validate queue indexes on startup and abort clearly if the file is corrupt |
| `queueMapDB.maxValidationEntries` | Integer | 100 | Maximum entries per MapDB index to sample during startup validation |

### Redis Options
| Option | Type | Default | Description |
|--------|------|---------|-------------|
| `queueRedis.enabled` | Boolean | `false` | Enable Redis backend |
| `queueRedis.host` | String | `localhost` | Redis server hostname |
| `queueRedis.port` | Integer | `6379` | Redis server port |
| `queueRedis.user` | String | (none) | Redis ACL user |
| `queueRedis.password` | String | (none) | Redis password; use a `{$secret:...}` reference |
| `queueRedis.tls` | Boolean | `false` | Connect over TLS, to Redis and to its sentinels. The JVM must trust the server's certificate, which must name the host connected to |
| `queueRedis.timeoutMillis` | Integer | `2000` | Longest wait for a pooled connection, to connect, and for each reply, 50 to 30000; a call that waits longer fails, and mail being received gets a temporary failure |
| `queueRedis.poolMaxTotal` | Integer | `10` | Connections in the pool, 1 to 1000 |
| `queueRedis.sentinel.master` | String | (none) | Name of the master Redis Sentinel monitors; reaches Redis through Sentinel instead of `host` and `port`, and follows the master when it fails over |
| `queueRedis.sentinel.nodes` | List | (none) | Sentinels as `host:port`; required with `sentinel.master` |
| `queueRedis.sentinel.user`, `queueRedis.sentinel.password` | String | (none) | ACL user and password of the sentinels |
| `queueRedis.queueKey` | String | `robin:queue` | Prefix of the queue's Redis keys |

### MariaDB Options
| Option | Type | Default | Description |
|--------|------|---------|-------------|
| `queueMariaDB.enabled` | Boolean | `false` | Enable MariaDB backend |
| `queueMariaDB.jdbcUrl` | String | `jdbc:mariadb://localhost:3306/robin` | JDBC connection URL |
| `queueMariaDB.username` | String | `robin` | Database username |
| `queueMariaDB.password` | String | _(empty)_ | Database password |
| `queueMariaDB.tableName` | String | `queue` | Table name for queue storage |
| `queueMariaDB.maxPoolSize` | Integer | `16` | Maximum pooled connections |
| `queueMariaDB.connectionTimeoutMillis` | Integer | `5000` | How long to wait for a pooled connection before failing; at least 250 |
| `queueMariaDB.socketTimeoutSeconds` | Integer | `60` | How long a query may wait for the database to answer; `0` leaves the driver's default |

### PostgreSQL Options
| Option | Type | Default | Description |
|--------|------|---------|-------------|
| `queuePgSQL.enabled` | Boolean | `false` | Enable PostgreSQL backend |
| `queuePgSQL.jdbcUrl` | String | `jdbc:postgresql://localhost:5432/robin` | JDBC connection URL |
| `queuePgSQL.username` | String | `robin` | Database username |
| `queuePgSQL.password` | String | _(empty)_ | Database password |
| `queuePgSQL.tableName` | String | `queue` | Table name for queue storage |
| `queuePgSQL.maxPoolSize` | Integer | `16` | Maximum pooled connections |
| `queuePgSQL.connectionTimeoutMillis` | Integer | `5000` | How long to wait for a pooled connection before failing; at least 250 |
| `queuePgSQL.socketTimeoutSeconds` | Integer | `60` | How long a query may wait for the database to answer; `0` leaves the driver's default |

## Example Configurations

### Example 1: MapDB (Production Default)
```json5
{
  queueInitialDelay: 10,
  queueInterval: 30,
  maxDequeuePerTick: 10,

  retry: {
    totalRetries: 168,
    firstWaitMinutes: 5,
    growthFactor: 2.0,
    maxWaitSeconds: 3600,
    jitterFraction: 0.2,
    maxAgeSeconds: 432000
  },

  queueMapDB: {
    enabled: true,
    queueFile: "/usr/local/robin/relayQueue.db",
    concurrencyScale: 32
  }
}
```

### Example 2: Redis Backend
```json5
{
  queueInitialDelay: 10,
  queueInterval: 30,
  maxDequeuePerTick: 10,

  retry: {
    totalRetries: 168,
    firstWaitMinutes: 5,
    growthFactor: 2.0,
    maxWaitSeconds: 3600,
    jitterFraction: 0.2,
    maxAgeSeconds: 432000
  },

  queueMapDB: {
    enabled: false
  },

  queueRedis: {
    enabled: true,
    host: "redis.example.com",
    port: 6379,
    queueKey: "robin:relay:queue"
  }
}
```

### Example 3: Redis with AWS Elasticache
```json5
{
  queueInitialDelay: 10,
  queueInterval: 30,
  maxDequeuePerTick: 10,

  retry: {
    totalRetries: 168,
    firstWaitMinutes: 5,
    growthFactor: 2.0,
    maxWaitSeconds: 3600,
    jitterFraction: 0.2,
    maxAgeSeconds: 432000
  },

  queueMapDB: {
    enabled: false
  },

  queueRedis: {
    enabled: true,
    host: "my-elasticache-cluster.abc123.0001.use1.cache.amazonaws.com",
    port: 6379,
    queueKey: "robin:queue"
  }
}
```

### Example 4: PostgreSQL Backend
```json5
{
  queueInitialDelay: 10,
  queueInterval: 30,
  maxDequeuePerTick: 10,

  retry: {
    totalRetries: 168,
    firstWaitMinutes: 5,
    growthFactor: 2.0,
    maxWaitSeconds: 3600,
    jitterFraction: 0.2,
    maxAgeSeconds: 432000
  },

  queueMapDB: {
    enabled: false
  },

  queuePgSQL: {
    enabled: true,
    jdbcUrl: "jdbc:postgresql://db.example.com:5432/robin_queue",
    username: "robin_user",
    password: "secure_password",
    tableName: "queue_items"
  }
}
```

### Example 5: MariaDB Backend
```json5
{
  queueInitialDelay: 10,
  queueInterval: 30,
  maxDequeuePerTick: 10,

  retry: {
    totalRetries: 168,
    firstWaitMinutes: 5,
    growthFactor: 2.0,
    maxWaitSeconds: 3600,
    jitterFraction: 0.2,
    maxAgeSeconds: 432000
  },

  queueMapDB: {
    enabled: false
  },

  queueMariaDB: {
    enabled: true,
    jdbcUrl: "jdbc:mariadb://db.example.com:3306/robin",
    username: "robin_user",
    password: "secure_password",
    tableName: "queue_items"
  }
}
```

### Example 6: Redis (Test/Inactive Configuration)
```json5
{
  queueInitialDelay: 10,
  queueInterval: 30,
  maxDequeuePerTick: 10,

  retry: {
    totalRetries: 168,
    firstWaitMinutes: 5,
    growthFactor: 2.0,
    maxWaitSeconds: 3600,
    jitterFraction: 0.2,
    maxAgeSeconds: 432000
  },

  queueMapDB: {
    enabled: false
  },

  // Redis backend disabled - will fall back to InMemory queue backend
  queueRedis: {
    enabled: false,
    host: "localhost",
    port: 6379,
    queueKey: "robin:queue"
  }
}
```

### Example 7: InMemory (Test Configuration)
```json5
{
  queueInitialDelay: 10,
  queueInterval: 30,
  maxDequeuePerTick: 10,

  retry: {
    totalRetries: 168,
    firstWaitMinutes: 5,
    growthFactor: 2.0,
    maxWaitSeconds: 3600,
    jitterFraction: 0.2,
    maxAgeSeconds: 432000
  },

  concurrencyScale: 32,

  queueMapDB: { enabled: false },
  queueRedis: { enabled: false },
  queueMariaDB: { enabled: false },
  queuePgSQL: { enabled: false }
}
```

## Implementation Details

### Architecture
All queue backends implement the `QueueDatabase` interface, providing:
- FIFO queue operations (enqueue, dequeue, peek)
- Size and empty checks
- Snapshot for read-only inspection
- Item removal by index or UID
- Clear all items

### Redis Backend
The Redis backend uses Jedis client library and provides:
- Each item as a hash of its queue fields and a payload string, indexed by sorted sets of creation time, due time, claim expiry and dead items
- Claims and their fences as Lua scripts, and outcomes as transactions that watch each item's claim
- A compact encoding of relay sessions as payloads, with Java serialization for other payloads
- Connection pooling for high performance
- Compatible with AWS Elasticache and standard Redis instances
- Configurable queue key for multi-tenant scenarios

### SQL Backends
MariaDB and PostgreSQL backends extend `SQLQueueDatabase`, which provides:
- Automatic table creation on initialization
- PreparedStatement usage to prevent SQL injection
- Java object serialization for queue items
- Connection management and error handling

### Selection Logic
The `QueueFactory` class handles backend selection based on configuration. Production code uses `PersistentQueue.getInstance()` which delegates to the factory for backend selection. Test code with all backends disabled automatically uses the in-memory implementation.

**Note:** The InMemory backend is automatically selected when all persistence backends are disabled, making it ideal for unit tests and development environments where persistence is not needed.
