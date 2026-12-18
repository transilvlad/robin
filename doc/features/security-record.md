# Per-message security records

Robin can write a bounded security record for each message processed by its
storage pipeline. The feature is disabled by default and uses PostgreSQL.

Robin creates the table and its indexes on first use, keeps the current and
next monthly partitions in place, and hourly drops partitions older than
`retentionMonths`. Schema changes run under a PostgreSQL advisory lock with a
short lock timeout, so several Robin instances can share one database.

## Configuration

In `server.json5`:

```json5
securityRecord: {
  onFailure: "continue", // continue, defer or reject
  pgsql: {
    enabled: true,
    jdbcUrl: "jdbc:postgresql://localhost:5432/robin",
    username: "robin",
    password: "{$secret:ROBIN_SECURITY_DB_PASSWORD}",
    tableName: "robin_security_record",
    retentionMonths: 12,
    maxPoolSize: 4,
    writeTimeoutMillis: 5000
  }
}
```

Keep `pgsql.enabled` false to leave recording off. Use a whole-value secret
reference for the password; Robin resolves it from its secrets file or the
matching `_FILE`/environment variable when configuration is loaded. Invalid
settings stop Robin at startup, and a reload that sets one keeps the configuration
it replaces; an unreachable database does not. The error names the setting's file
and section, such as `server.json5 securityRecord.pgsql: maxPoolSize must be
between 1 and 16`.

The database and role must exist. The role needs permission to create the
table, indexes and partitions and to drop expired partitions. Grant read-only
roles to reporting tools rather than reusing Robin's role.

| Setting | Default | Range |
|---|---|---|
| `tableName` | `robin_security_record` | lowercase SQL identifier, up to 35 characters |
| `retentionMonths` | 12 | 1–120 |
| `maxPoolSize` | 4 | 1–16 |
| `writeTimeoutMillis` | 5000 | 250–30000; bounds connection wait and each statement |

The table is range-partitioned by `recorded_at`, with a primary key of
`(recorded_at, record_id)`. An existing table that is not partitioned or lacks
the expected columns is reported as an error and is not replaced. Pool and
table settings take effect on restart.

## Failure handling

- `continue` (default) records the final outcome asynchronously through a
  bounded in-memory buffer. A failed batch is retried once; database errors
  and a full buffer are logged (at most once a minute) and counted in
  `robin.security.record.dropped`. Mail is never stopped.
- `defer` writes a `processing` row synchronously before scanner and delivery
  processing. A failed write returns `451 4.3.0`.
- `reject` behaves like `defer` but returns `550 5.3.0`.

With `reject`, every message gets the permanent `550` while the database is
down or slow to answer, and senders return it to its author instead of trying
again. Prefer `defer` when records must be complete: mail waits at the sender
and arrives once the database recovers.

Refused messages are counted in `robin.security.record.failure`. In `defer`
and `reject` modes, size `maxPoolSize` for concurrent message completion: each
synchronous write holds a connection for up to `writeTimeoutMillis`.

The final outcome is written asynchronously in every mode as an upsert. If it
cannot be written, a strict-mode row stays in `processing` state; Robin does
not refuse mail after it may already have been delivered. In `continue` mode,
records still buffered when Robin stops abruptly are lost.

## Record contents

The table includes `recorded_at`, `record_id`, `session_uid`, `message_id`,
`protocol`, `direction`, `policy`, `outcome`, `smtp_status`, `request_ids`,
`message_bytes`, `duration_ms`, `record_version` and `details` (`JSONB`).
`outcome` is `processing`, `accepted`, `proxied`, `blackholed`,
`temp_rejected`, `perm_rejected` or `failed`.

Details contain bounded connection metadata, sender and recipient domains,
and scanner summaries such as Rspamd scores, actions and the ten
highest-weighted symbols, and ClamAV signatures. The record does not include
message bodies, address local-parts, filenames or full URLs.