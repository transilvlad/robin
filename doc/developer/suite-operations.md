# Suite operations and recovery

The suite is a production-oriented baseline, not a guarantee that an arbitrary
host is production-ready. Use a dedicated Linux Docker host, a reviewed Git
release, trusted image pins and the [deployment examples](../../examples/docker-compose/README.md).
Never run the fault-injection `.integration/` tests against this deployment.

Production Dovecot replaces its demo certificate settings rather than loading
them before an override. A clean production install needs only the operator's
`fullchain.pem` and `privkey.pem`, not generated demo certificates.

## What must survive

| State | Location |
|-------|----------|
| Users, aliases, queue records, authoritative config, Admin settings, Roundcube database | PostgreSQL in the `suite-postgres-data` named volume |
| Pending message bodies and Robin storage | `store/robin` and any explicitly configured queue files |
| Mailboxes | `store/dovecot` (Dovecot) or the `suite-cyrus-data` named volume (Cyrus IMAP) |
| Rspamd statistics/state | Redis and Rspamd named volumes; Admin's Rspamd workspace in `suite-rspamd-store`; `.suite/etc/rspamd/local.d` |
| ClamAV signatures | `suite-clamav-data` named volume (re-downloadable) |
| Admin identity, gateway CA, agent/installer state, telemetry | Included Admin named volumes |
| Bootstrap/config templates and service configuration | `.suite/cfg`, `.suite/etc`, Compose files |
| Credentials/encryption keys | `.suite/.env`, `.suite/secrets`, DKIM keys, operator TLS directory |
| PostgreSQL backups and WAL, with the standby overlay | `POSTGRES_BACKUP_DIR` (pgBackRest repository, on separate storage) |

Restoring queue records without their message bodies can lose accepted mail.
Restoring fresh Admin encryption keys can make stored credentials unreadable;
restoring a different Roundcube session key invalidates sessions. Treat this as
one recovery unit. Database configuration remains authoritative: changing a
checked-in template does not change an existing database row or config cache.

## Restart after a host or Docker interruption

For optional PostgreSQL TLS, retain the TLS overlay and certificate paths in
the deployment's Compose inputs. Follow [PostgreSQL TLS](robin-suite.md#postgresql-tls)
when enabling it or renewing certificates. Recreate only PostgreSQL during a
maintenance window; its runtime key copy is held in tmpfs and rebuilt from file
secrets at startup. Back up the operator-owned source certificate and key.

Robin, PostgreSQL, Redis, scanning services and the selected mailbox backend use
`restart: unless-stopped`. Explicitly stopped containers remain stopped. This
policy does not restart a process merely because its health check fails or
guarantee dependency health ordering when Docker restarts. Robin exits when it
fails to start, for example while a database it needs is unreachable or another
process holds one of its SMTP ports, so the policy starts it again.

Inspect service health and logs before resuming mail flow. Use the normal Compose
configuration with the selected mailbox backend to bring services back up;
do not enable both mailbox backends. Preserve existing volumes and configuration.
Recreate affected containers when applying changed images or container
configuration; do not rerun fresh-install initialization as a recovery shortcut.

## Cold backup

`.suite/recovery.py` provides an explicit maintenance-window snapshot. It requires
root, Python 3.11+, the local default Docker context, Git and Docker Compose. It
does not support a remote Docker daemon, externally hosted databases, external
PostgreSQL tablespaces, or message files outside Compose mounts. Additional
module stacks deployed by the installer are separate projects: back them up
and stop their database writers too. Database clients outside Docker must be
quiesced by the operator.

Run from the reviewed checkout after setting the same `COMPOSE_FILE` in
`.suite/.env` that was used for deployment. Use an absolute destination outside
all mounted directories, with sufficient room for data **and runtime images**:

```bash
docker image inspect alpine:3.23 >/dev/null || docker pull alpine:3.23
sudo python3 .suite/recovery.py backup /srv/robin-backups/2026-10-11-before-upgrade
```

The tool takes a host-local exclusive operation lock, stops every running
service in this Compose project (including PostgreSQL), verifies there are no
remaining running project containers or other mounted-data writers, then copies
bind-mounted state and existing named volumes with numeric ownership preserved.
Logs and the Docker socket are excluded. This is a **cold physical PostgreSQL
snapshot**, not a portable logical dump. It also saves actual runtime images,
image IDs, the Git revision, deployment inputs and previously running services.
It does not rely on an image's mutable tag still pointing to the same build.
The current Compose inputs must match the containers' recorded configuration
hashes; take the backup **before** editing deployment settings. Missing mounted
data and unconfigured anonymous/runtime volumes stop backup instead of producing
a success-shaped incomplete archive.

`deployment.tar` includes the configuration and production templates, both
database-init trees, mailbox Compose includes, migrations, Cyrus support files,
top-level entrypoint scripts and Compose overlays. Recorded local Compose files,
required service `env_file` inputs and file-backed Docker configs/secrets are
also inventoried; missing required inputs stop backup **before quiescing**.
Inputs outside `.suite` that are not already bind mounts are archived under
`external-inputs/` with their original paths in `manifest.json`.
Read-only bind inputs outside `.suite` remain in the separate mount archives,
not just in the deployment-input envelope. Named database/mailbox/queue volumes
keep the existing independent, deduplicated inventory.

A checksummed private `compose.resolved.json` preserves the fully resolved model
and interpolated operator values, including shell overrides absent from `.env`.
It removes dependence on transitive/remote Compose includes for reconstruction;
literal dollar signs are escaped for re-reading by Compose. This file contains
secrets and must be protected like the archives. The input-file checksums and
directory inventory are verified before writing `COMPLETE` and before restore.
File symlinks are dereferenced into the archive; directory symlinks require an
explicit separate backup and are rejected rather than silently truncating
their tree.
Restore requires matching deployment files/directories already on the target;
it does not silently copy them over operator state. Path-only `.env` relocation
is allowed, but resolved runtime settings must still match. Older snapshots
without the resolved model/input inventory require independent audited recovery;
this tool will not label them reconstructible or bypass the missing proof.

`COMPLETE` is written only after archives and checksums finish. A failure leaves
an incomplete snapshot for investigation; never restore it or delete the
previous good snapshot. Neither success nor failure restarts services
automatically. Keep mail unavailable until the snapshot is complete, then
explicitly restart the previously running services listed in `manifest.json`.
Do not enable previously inactive profiles while resuming.

The snapshot contains database password hashes, private keys, application
secrets and mail. It is root-private, **not encrypted**. Encrypt and copy it
off-host using your authenticated backup system; keep a previous generation,
monitor job failures and available disk, and test decryption and restore
regularly. Checksums detect accidental corruption, not a malicious replacement.
Only restore operator-trusted snapshots. No pruning or remote upload is done
automatically.

For larger installations, replace the downtime-heavy physical snapshot with
coordinated database/filesystem snapshots or a PostgreSQL-aware backup system.
An independent `pg_dump` is useful for logical migration but is not by itself a
consistent backup of queue payloads, mailboxes or separate module databases.

## Fresh-host restore

Restore onto a dedicated host with **no suite containers**, empty data
directories and empty/absent suite volumes. The tool refuses to overwrite
existing data; a partially failed restore needs operator investigation or a
new empty target, not an automatic cleanup. Fixed names prevent safely running
two suites on the same Docker daemon. Keep public mail/DNS cut over only after
verification.

1. Verify/decrypt a trusted complete snapshot. Read its `manifest.json`; check
   the recorded Git revision, images and mount set. Retrieve that same source
   revision. Keep the snapshot outside the new checkout.
2. Restore deployment inputs from `deployment.tar` into the new `.suite/`
   **before** resolving Compose. Review recorded `operatorInputs`, including
   any `external-inputs/` mapping, and restore required external file-backed
   configs/secrets before configuration resolution. Review `.env` paths;
   relocate `MAIL_TLS_DIR`
   to an empty dedicated directory on the new host if needed. Keep the same
   mounted basenames and service/target mapping. Copy the file-backed secrets
   and retain the original encryption keys; do not run `init-secrets.sh` first.
3. Run the recovery command below. Existing deployment files/directories must
   match the snapshot; existing mail/database/queue data must be empty.
   The tool restores TLS and data mounts, named volumes and saved images, but
   never starts services or runs new-database init scripts. All bind-archive
   roots and target basenames are checked before any data restore begins:
   a bad bind later in the inventory cannot create an earlier fresh volume
   first. Empty/malformed bind roots and basename changes are rejected;
   parent-only relocation remains supported.

For a deployment whose original external/transitive Compose includes are no
longer available, make a private copy of `compose.resolved.json` and review
relocation of bind sources and config/secret file paths. Keep all other runtime
settings and named-volume identities unchanged. Set `COMPOSE_FILE` to that
reviewed copy while running `recovery.py restore`; use the same copy followed
by `images.yaml` for explicit startup afterward. Do not edit the checksum-covered
snapshot itself or treat the flattened model as an upgrade. The restore guard
ignores only build contexts and relocatable input paths when comparing the
resolved model; changed credentials, commands, listeners or resource policy
block restoration before data writes. Archived local source files remain
available for audit even when reconstruction uses the flattened model.

```bash
# Extract only a trusted operator snapshot. This contains secrets.
sudo tar -xpf /srv/restore/deployment.tar -C /opt/robin/.suite
sudo chmod 600 /opt/robin/.suite/.env
cd /opt/robin
sudo python3 .suite/recovery.py restore /srv/restore --confirm-fresh-target

# Use the exact old runtime images. The image lock suppresses builds and pulls.
# Include the production overlay only if it was used by the original deployment.
docker compose --project-directory .suite \
  -f .suite/docker-compose.yaml -f .suite/docker-compose.override.yaml \
  -f .suite/docker-compose.production.yaml -f /srv/restore/images.yaml \
  config --quiet
docker compose --project-directory .suite \
  -f .suite/docker-compose.yaml -f .suite/docker-compose.override.yaml \
  -f .suite/docker-compose.production.yaml -f /srv/restore/images.yaml \
  up -d --no-build --pull never --wait --wait-timeout 600
```

The bootstrap Alpine image is not a saved persistent runtime: pre-pull the
reviewed image on the target. Pin remote Admin Compose includes to the recorded
release too; an image archive alone does not replace those source definitions.
Do not restore to a new PostgreSQL major version. A physical backup is tied to
its platform and database binary version; recover the old deployment first and
perform a separate logical migration/`pg_upgrade` later.

Portable mocked input/archive/restore checks can run without Docker:

```powershell
$env:ROBIN_RECOVERY_DOCKER_TEST='0'
py -m unittest discover -s .suite\tests -p test_recovery_offline.py -v
```

These use tiny synthetic archives and mocked host operations. They do not
prove Linux operation locking, actual Compose reconstruction, filesystem
ownership, image loading or fresh-host PostgreSQL recovery; those still require
a separately authorized isolated Linux/Docker restore drill.

Before DNS cutover, verify mailbox users/aliases and Admin access, the config
store and cache, queue counts and representative payload paths, mailbox
ownership (5000:5000), TLS identity/expiry, SMTP/IMAPS and successful delivery.
Recovering the same queue may resend mail whose remote acceptance occurred
before a lost local acknowledgment: duplicates are possible. Never clear the
queue to make restore look healthy.

## PostgreSQL standby and point-in-time recovery

The cold backup loses every change since it was taken and stops the suite to
take it. `.suite/docker-compose.postgres-replica.yaml` adds two things to
PostgreSQL, which holds the queue, users and configuration:

- Continuous WAL archiving with pgBackRest to `POSTGRES_BACKUP_DIR`. The
  database can be restored to any moment since the older of two full backups,
  to within `POSTGRES_ARCHIVE_TIMEOUT` (60 seconds) of a failure, without
  stopping the suite for backups.
- `suite-postgres-standby`, a streaming standby on its own volume, which takes
  over within seconds when the primary fails.

Both run on this host. The standby covers a failed PostgreSQL, a damaged data
volume, or a failed disk when Docker keeps its volumes on another disk; the
archive covers the host, provided `POSTGRES_BACKUP_DIR` is on storage that does
not fail with it, such as a network share or another machine's disk. Message
bodies and mailboxes are files: keep taking cold backups for them.

Replication is asynchronous. In an unplanned failover the standby can miss the
transactions of the last moments before the primary failed, so a message Robin
accepted just then can lose its queue row. Robin keeps its message files until
the hourly [queue file sweep](../features/queue.md#queue-unavailable) removes
them a day later; look for them in `<storage.path>/queue` during that day. For
a planned switchover, stop the primary first: PostgreSQL sends the standby all
of its WAL as it stops.

Cold backups leave the pgBackRest repository out: it is a backup already, and
restoring an older copy of it would replace the backups taken since.

### Enabling

1. Create the replication password; existing secrets are not rotated:

   ```bash
   .suite/init-secrets.sh
   ```

2. In `.suite/.env`, add the overlay after the other suite files and name the
   repository directory. PostgreSQL's container user (999) is given the
   directory when PostgreSQL starts. On a network share that does not let root
   change owners, such as NFS with `root_squash`, let uid 999 write there
   yourself: PostgreSQL starts either way, and warns in its container log when
   it cannot write to the repository:

   ```dotenv
   COMPOSE_FILE=docker-compose.yaml:docker-compose.override.yaml:docker-compose.production.yaml:docker-compose.postgres-replica.yaml
   POSTGRES_BACKUP_DIR=/mnt/robin-pgbackrest
   POSTGRES_BACKREST_IMAGE=robin-suite-postgres:2026-12-14
   ```

   The image adds pgBackRest, from the PostgreSQL apt repository, to
   `POSTGRES_IMAGE`. Give it a release-specific tag like Robin's, and record it
   in the reviewed image lock for both `suite-postgres` and
   `suite-postgres-standby`.

3. Build the image and restart PostgreSQL on it. Mail gets temporary failures
   while it restarts. Create the stanza straight away: until it exists, every
   WAL segment fails to archive and stays in the data volume.

   ```bash
   cd .suite
   docker compose build suite-postgres
   docker compose up -d suite-postgres
   docker compose exec -u postgres suite-postgres pgbackrest stanza-create
   docker compose exec -u postgres suite-postgres pgbackrest check
   docker compose exec -u postgres suite-postgres pgbackrest backup --type=full
   ```

4. Start the standby. At every start, the primary gives the `replicator` role
   the password in `secrets/postgres_replication_password` and creates the
   standby's replication slot if it is missing, and logs a line starting
   `Replication role replicator`. The standby logs in only as `replicator`, and
   copies the database on its first start:

   ```bash
   docker compose up -d suite-postgres-standby
   docker compose exec -u postgres suite-postgres psql -c 'SELECT application_name, state FROM pg_stat_replication'
   ```

   `suite_standby | streaming` means it is following the primary. While it
   waits for the primary, the standby logs why, such as a refused password.
   After changing the replication password, restart the primary and then the
   standby.

With the overlay, PostgreSQL writes its client authentication at every start.
The `postgres` superuser logs in only through the container's socket, as
`docker compose exec` does, never over the network. Other containers on the
suite's network log in with their passwords, as before. Every other address is
another host, such as a [standby on another host](#a-standby-on-another-host)
or an [added Robin node](#adding-a-robin-node): with
[TLS](robin-suite.md#postgresql-tls) enabled, it must use TLS. Streaming
replication accepts only `replicator`, and from another host only over TLS.
Connections through a published port count as another host's even when Docker
shows them coming from its own gateway.

### Backups and monitoring

pgBackRest keeps two full backups and the WAL since the older one. Take a full
backup each week and a differential one on the other days, from the host's
crontab:

```cron
15 2 * * 0   cd /opt/robin/.suite && docker compose exec -T -u postgres suite-postgres pgbackrest backup --type=full
15 2 * * 1-6 cd /opt/robin/.suite && docker compose exec -T -u postgres suite-postgres pgbackrest backup --type=diff
```

Alert when either fails, and watch:

- `pg_stat_archiver`: a rising `failed_count`, or a `last_failed_time` later
  than `last_archived_time`, means WAL is not reaching the repository, and
  PostgreSQL's log says why. A failing repository never stops PostgreSQL: WAL
  waits in the data volume until `POSTGRES_ARCHIVE_QUEUE_MAX` (4GB) of it
  waits, and then pgBackRest drops it, logging `dropped WAL file` for each, and
  tells PostgreSQL it was archived. The archive then has a gap that
  point-in-time recovery cannot cross: take a full backup once the repository
  works again. `pgbackrest check` tests the whole path.
- The primary's container log: a warning that postgres cannot write to
  `/var/lib/pgbackrest` means archiving and backups fail until it can.
- `pg_stat_replication` on the primary: the standby should be `streaming`. A
  standby that stops for longer than `POSTGRES_MAX_SLOT_WAL_KEEP_SIZE` (8GB) of
  writes loses its slot and catches up from the archive instead.

### Failing over to the standby

Clients reach PostgreSQL as `postgres-backend`, which only `suite-postgres`
answers to. Failing over moves the standby's volume under `suite-postgres`, so
no client changes:

1. Stop the primary, whether or not it still runs. Two primaries must never
   run at once.

   ```bash
   docker compose stop suite-postgres
   docker compose exec -u postgres suite-postgres-standby psql -c 'SELECT pg_promote()'
   docker compose stop suite-postgres-standby
   ```

2. Swap the volumes in `.suite/.env`, and start PostgreSQL on the promoted
   data:

   ```dotenv
   POSTGRES_DATA_VOLUME=postgres-standby-data
   POSTGRES_STANDBY_VOLUME=postgres-data
   ```

   ```bash
   docker compose up -d suite-postgres
   docker compose exec -u postgres suite-postgres pgbackrest check
   docker compose exec -u postgres suite-postgres pgbackrest backup --type=full
   ```

3. Rebuild the standby. It refuses to start on the former primary's data. Once
   that data is no longer needed, remove the standby's volume and start it, and
   it copies the database again. After this failover that volume is
   `suite-postgres-data`, and after the next, which swaps the two lines back,
   `suite-postgres-standby-data`, so take its name from
   `POSTGRES_STANDBY_VOLUME`. Docker refuses to remove a volume that a
   container, such as `suite-postgres`, still uses:

   ```bash
   docker compose rm -sf suite-postgres-standby
   standby_volume="$(docker compose config --environment | sed -n 's/^POSTGRES_STANDBY_VOLUME=//p')"
   docker volume rm "suite-${standby_volume:-postgres-standby-data}"
   docker compose up -d suite-postgres-standby
   ```

In a test with Robin queueing about four messages a second, the primary was
killed and the standby took over in 16 seconds; every accepted message was
delivered once.

### Restoring to a point in time

To undo a mistake, such as a deleted table, restore the database as it was
just before it. Stop the whole suite, restore, and start PostgreSQL alone to
take a new full backup. The standby still holds the history the restore
undid, so rebuild it before starting the rest, removing the volume
`POSTGRES_STANDBY_VOLUME` names as after a failover:

```bash
docker compose stop
docker compose run --rm --no-deps -u postgres --entrypoint pgbackrest suite-postgres \
  restore --delta --type=time --target="2026-12-14 09:30:00+00" --target-action=promote
docker compose up -d --no-deps suite-postgres
docker compose exec -u postgres suite-postgres pgbackrest backup --type=full
docker compose rm -sf suite-postgres-standby
docker volume rm suite-postgres-standby-data
docker compose up -d
```

Queue rows come back as they were at
the target time, while message files stay as they are now: rows for messages
delivered since will deliver them again, and messages accepted since have files
but no rows.

## Upgrade and rollback

Do not run unattended `git pull && docker compose pull && up` on live mail.
Review source changes, database schemas and every changed image digest. Pin
the release and external images; save the old runtime image set.

For local Maven builds after dependency upgrades, use `mvn -B clean package` to
remove superseded JARs from `target/classes/lib`. JDK image updates require
rebuilding and recreating the affected containers. Verify `java -version` in
the build and runtime images for each deployed architecture, then check the
running JVM and mail/TLS flows after deployment.

1. Schedule a maintenance window, quiesce clients/automation and take a complete
   snapshot. Confirm the snapshot exists off-host before changing state.
2. Change to the reviewed source/image release without discarding local
   configuration or operator edits. Do not use forced Git resets. Keep secrets
   stable unless credential rotation is intentionally coordinated.
3. Compare Compose output without sharing resolved secrets. Build the new Robin
   image with `INCLUDE_CFG=false`; test on a separate host first. Persisted config
   changes go through Admin or an explicit transaction in the config store;
   check base **and per-server overrides**, not just `.suite/cfg`.
4. Start and verify services, then verify mail flow and queue progression before
   admitting live traffic. Health checks only establish process/service health.

An incompatible SQL queue schema now stops startup without renaming or deleting
the old table. Back up and explicitly migrate/drain pending mail using compatible
software; adding empty columns or choosing a new table is not a migration.
See [queue upgrades](../features/queue.md#sql-startup-and-upgrades).

Nodes with `distributed-rate.json5` enabled used to share their connection
counts only. They now also share the `submissionLimits` budgets and
`queue.maxConcurrentPerDestination`, with the numbers as configured: a cluster
of five nodes with `maxConcurrentPerDestination: 2` delivered ten messages at a
time to a destination and now delivers two. Before upgrading such a cluster, set
these limits to what all its nodes together are to allow. See
[sharing limits between nodes](../features/dos-protection.md#sharing-limits-between-nodes).

Rollback is not just changing an image tag after schema migrations. If the new
release mutated state, stop it and recover the coherent pre-upgrade snapshot
onto a fresh target. Account for mail accepted since that snapshot: restoring
older data can lose new mail. Keep the newer state for reconciliation, rather
than deleting it. Do not use `down -v`, delete `store/`, or auto-empty a queue.

## Adding a Robin node

Several Robin nodes can share the suite's PostgreSQL queue when each has its own
`queue.nodeId`; [Running several nodes](../features/queue.md#running-several-nodes)
explains how rows are owned. Each node keeps queued message bodies in its own
`store/`, so a node can deliver only the rows it owns.

Before you start:

- Run the same Robin release on every node. Releases from before node ownership
  ignore `owner_node` and claim every row.
- The new node must reach the same PostgreSQL, Redis, mailbox backend, Rspamd and
  ClamAV. The suite's Compose files run these on one host and publish none of
  them, so a second host needs its own private network to them; use
  [PostgreSQL TLS](robin-suite.md#postgresql-tls) for the database.
- Give each node a fixed node name (`mta-1`, `mta-2`) and configuration store
  server ID (`robin1`, `robin2`). Never run two nodes with the same name, and do
  not rename a node while it holds queued mail.
- The API calls below go to each node's API port with the shared Basic
  credential, through the loopback-only diagnostic overlay described under
  [Services](robin-suite.md#services).

Steps, on a running single-node installation:

1. Name the first node in the configuration store, through Admin or one
   transaction. The base `queue.json5` needs an empty `nodeId`: installations
   seeded before this release have none, and an override of a key the base does
   not have is ignored, with a warning in Robin's log. Never put a node's name in
   the base, as every node would take it and claim rows whose files it does not
   have.

   ```sql
   BEGIN;
   UPDATE robin_config_store
      SET payload_json = payload_json || '{"nodeId": ""}',
          updated_epoch = extract(epoch FROM now())::bigint
    WHERE server_id = 'default' AND file_name = 'queue.json5';
   UPDATE robin_config_store
      SET sha256 = encode(sha256(convert_to(payload_json::text, 'UTF8')), 'hex')
    WHERE server_id = 'default' AND file_name = 'queue.json5';
   INSERT INTO robin_config_store (server_id, file_name, payload_json, updated_epoch, sha256)
   VALUES ('robin1', 'queue.json5', '{"nodeId": "mta-1"}', extract(epoch FROM now())::bigint,
           encode(sha256(convert_to('{"nodeId": "mta-1"}', 'UTF8')), 'hex'));
   COMMIT;
   ```

2. Restart Robin and check that `GET /client/queue/info` reports
   `"nodeId":"mta-1"`.
3. Give the first node the rows no node owns:

   ```bash
   curl -s -u "$ROBIN_API_AUTH" -X POST -H "Content-Type: application/json" \
     -d '{"unowned":true}' http://127.0.0.1:28090/client/queue/adopt
   ```

   Repeat until `notReady` is empty and `GET /client/queue/list?unowned=true`
   reports a `total` of 0. Rows being delivered at that moment are not ready;
   so are rows a killed process left claimed, until `claimTimeoutSeconds`
   (300 by default) passes. The new node would claim any row still without an
   owner, and it does not have that row's file.
4. Share limits through Redis. First give every node the Redis password: in the
   reviewed production Compose inputs, add the `redis_password` secret and
   `REDIS_PASSWORD_FILE=/run/secrets/redis_password` to each Robin service, and
   recreate it. Then set `enabled: true`, `host: "redis-backend"` and
   `password: "{$secret:REDIS_PASSWORD}"` in the base `distributed-rate.json5`
   and restart Robin. In this order: a node without the secret refuses to
   start. Robin logs `Shared limits use Redis redis-backend:6379`, and Redis holds
   a `robin:conn:node:*` key for each running node, kept for `leaseSeconds`
   (60) after it stops.
5. Start the new node with its own `store/` and configuration volume,
   `serverId: "robin2"` in its `config.json5`, and its override
   `{"nodeId": "mta-2"}` stored before it first starts. Keep its
   `stop_grace_period` (60 s in the production overlay) above
   `queue.shutdownGraceSeconds` (30 s), so a stop hands back the deliveries it
   has not finished instead of leaving them claimed until the claim times out.
   Check that `GET /client/queue/info` on it reports `"nodeId":"mta-2"`.

Each node delivers only its own rows, so a node that is down holds its mail
until it returns. To take a node out for good, drain its queue or move it to
another node: see [Running several nodes](../features/queue.md#running-several-nodes).
Once the mail it handed over is delivered, delete its override rows and its
`store/`. Bounce another node's mail through that node: a bounce sent to the
wrong node lists the row under `otherNode` and bounces nothing.

## Moving PostgreSQL, ClamAV and Admin's Rspamd store to named volumes

Installations created before these services used named volumes keep their data
in `store/postgres`, `store/clamav` and `store/rspamd`. The current Compose files
no longer mount those folders, and PostgreSQL initializes a **new empty
database** in an empty volume. Before starting the new release, take a backup,
stop the old services and copy each folder into its volume:

```bash
docker compose --project-directory .suite stop suite-postgres suite-clamav suite-admin
docker compose --project-directory .suite up --no-start --no-deps suite-postgres suite-clamav suite-admin
docker run --rm -v "$PWD/store/postgres:/from:ro" -v suite-postgres-data:/to alpine:3.23 \
  sh -ec 'cp -a /from/. /to/; chown -R 999:999 /to'
docker run --rm -v "$PWD/store/clamav:/from:ro" -v suite-clamav-data:/to alpine:3.23 \
  sh -ec 'cp -a /from/. /to/; chown -R 100:101 /to'
docker run --rm -v "$PWD/store/rspamd:/from:ro" -v suite-rspamd-store:/to alpine:3.23 \
  sh -ec 'cp -a /from/. /to/; chown -R 1000:1000 /to'
docker compose --project-directory .suite up -d
```

Verify the databases and mail flow before deleting the old folders.

## Existing demo installation: explicit migration

New-database initialization scripts run **only on an empty PostgreSQL data
directory**. The deployment examples do not convert an old privileged `robin`
installation automatically. Perform this work with a maintenance superuser in
a planned outage and rehearse against a restored copy first:

1. Inventory databases, table/sequence ownership, users, queue schema/payloads,
   named volumes, literal credentials, config-store overrides and installed
   modules. Take a coherent backup before stopping the old service set.
2. Create/rotate the scoped `robin_mta`, `robin_mailbox`, `robin_admin`,
   `robin_roundcube` and `robin_monitor` roles using independent external
   credentials. Keep a maintenance superuser unavailable to applications.
   Follow `.suite/db-init/00-create-roles.sh` for intended grants, but **do not
   blindly rerun it**: it contains CREATE statements for an empty installation.
   Apply only reviewed role/grant changes with safely bound password values.
3. Transfer Robin's existing config/queue tables and their sequences to
   `robin_mta`, Admin-owned tables/sequences to `robin_admin`, and the Roundcube
   database/tables to `robin_roundcube`. Grant directory SELECT to MTA/mailbox,
   mailbox-directory DML to Admin, and Admin access to Robin config/queue.
   Apply future-object default privileges under the actual object-owning role.
   Do not use `REASSIGN OWNED BY robin` blindly: the old role may own unrelated
   data. Do not delete the old role until all dependencies have been audited.
4. Replace stored literals with external-secret references in every applicable
   config layer. Configure required config-store sync, a writable `robin-config`
   cache, and the read-only bootstrap file. Ensure deployed Admin-managed rows
   have the production mail/TLS/scanner policy, not stale test behavior.
5. Supply public TLS, secrets and the independent Roundcube session key. Verify
   mailbox path/ownership and backend connectivity. Remove or rotate sample
   users only after checking their mail/data; never delete them automatically.
6. Validate each new role with its real application queries and disallowed
   operations, then start services in dependency order and perform acceptance.
   Keep the rollback snapshot and old state until the migration is accepted.

This intentionally requires operator choices about existing data/ownership;
there is no catch-all migration script that guesses which tables are safe.

## Single-host resource baseline

The production overlay supplies hard memory, equal memory-plus-swap, CPU and
PID limits for core services, plus shutdown grace periods. These are safety
ceilings, not reservations or a proven user/message capacity:

| Service | RAM ceiling | CPU ceiling | PID ceiling |
|---------|-------------|-------------|-------------|
| PostgreSQL | 1 GiB | 2 | 256 |
| Redis | 512 MiB | 1 | 128 |
| Rspamd | 1 GiB | 2 | 256 |
| ClamAV | 4 GiB | 2 | 256 |
| Robin | 1.5 GiB | 2 | 256 |
| Roundcube | 512 MiB | 1 | 128 |
| Dovecot or Cyrus | 1 GiB | 2 | 384 / 256 |
| Cyrus IMAP proxy, when selected | 128 MiB | 1 | 64 |

Core memory ceilings total 9.5 GiB with Dovecot, or 9.625 GiB with Cyrus.
Add the selected Admin/observability/modules' reviewed limits, host memory,
filesystem cache and operating margin. A dedicated 16 GiB host is a planning
starting point for this baseline, not a supported capacity guarantee; do not
launch the full profile into an 8 GiB Docker VM. CPU ceilings may be
oversubscribed and do not imply that much sustained CPU is available. Override
limits in a reviewed final Compose file when workload measurements justify it,
and verify actual container limits with preflight.

ClamAV's 4 GiB allowance accounts for database reload headroom. Robin's 1 GiB
heap needs additional native/thread memory within its container. PostgreSQL has
128 MiB shared memory and a two-minute shutdown grace period. Container limits
do not configure PostgreSQL buffers/pools, Redis maxmemory/eviction/persistence
or scanner queues: those still require data- and workload-specific policy.

Dovecot explicitly retains one isolated login process per connection, with
100 IMAP login processes and 100 IMAP workers. TLS proxies remain alive after
authentication; `client_limit=500` does not multiply the connection ceiling in
this mode. ManageSieve has 20 login and 20 worker processes. Cyrus starts with
128 IMAP, 16 Sieve and 16 LMTP children. These are ceilings, not promises that
all sessions can be active at once within the memory budget. SMTP still has
20 active workers per listener: its 100-connection setting is not 100 active
handlers. Size intake, scan/auth latency, SQL pools and delivery together.

Before recreating an existing deployment with these limits, record actual
working sets, process/FD peaks and database/scanner reload behavior. A dataset
that already exceeds a new ceiling needs an explicit maintenance/sizing plan;
do not force the new profile onto it or treat OOM/restart loops as acceptance.

## Delivery shaping and retry lifetime

The production queue keeps eight workers and sixteen in-flight items, admitting
at most two deliveries per MX destination domain or direct SMTP/LMTP endpoint.
Saturated destinations are durably deferred for five seconds without consuming
a delivery retry; other destinations can still progress. Limits are
process-local, not distributed tenant quotas.

Temporary delivery failures start at five minutes with exponential backoff,
20 percent jitter and a one-hour maximum wait including jitter. Accepted mail
has an explicit five-day maximum queue age. The 168-retry count allows that
lifetime even with earliest jitter; age can still expire sooner while work is
deferred. Permanent failures and expired mail use the existing DSN/dead-letter
path rather than pretending delivery succeeded. These settings are outage
tolerance, not a promise of successful delivery or five days of live DNS retries.

Existing authoritative queue rows need a reviewed base-row migration, including
the new fields, plus runtime fingerprint/restart acceptance. Replacing the
bootstrap `queue.json5` does not update a populated configuration store.

## Redis memory and persistence

Production Redis uses a 192 MiB dataset ceiling within its 512 MiB container,
`noeviction`, and AOF with `appendfsync everysec`. Reviewed Redis images must
support Redis 7+ multi-part AOF. The shared instance contains learned/statistical
and application state, not just disposable cache: full memory refuses writes
instead of evicting existing keys. Alert on rejected writes, memory, AOF errors,
rewrite duration and disk space. Rspamd learning failures require investigation
even when message scanning still succeeds. Leave headroom for allocator/RSS,
client buffers and copy-on-write; these limits are not a measured dataset capacity.

An OS/power failure can lose roughly the latest second of Redis writes; storage
stalls can extend that window. Accepted mail remains in PostgreSQL and the mail
spool, not this shared Redis instance. An hourly RDB snapshot provides a
secondary recovery artifact; back up both it and the complete AOF directory
with the rest of the recovery unit. Runtime `CONFIG SET` changes are not a persistent override of the reviewed
startup policy.

**Existing RDB-only installations require explicit migration.** Simply enabling
AOF at startup can ignore an existing RDB and start empty. The entrypoint refuses
nonempty data without the expected multi-part AOF manifest; it never deletes or
automatically converts the dataset. First take a coherent backup using the old
deployment inputs. On the still-running old Redis, authenticate with its secret,
run `CONFIG SET appendonly yes`, wait for `INFO persistence` to show
`aof_enabled:1`, `aof_rewrite_in_progress:0` and
`aof_last_bgrewrite_status:ok`, then run `CONFIG REWRITE`. Verify the key inventory
and a nonempty `/data/appendonlydir/appendonly.aof.manifest`, then perform a
controlled restart with the production overlay and recheck state/authentication.
Custom Redis paths, older AOF layouts and datasets exceeding the new ceiling
need a separately reviewed conversion/sizing plan. Do not remove the data or
manifest guard to make a failed startup appear successful.

## Antivirus work and update policy

The production ClamAV image must support its documented `CLAMD_CONF_*` and
`FRESHCLAM_CONF_*` entrypoint settings. The suite sets a 20 MiB INSTREAM ceiling,
50 MiB individual expanded-file and 100 MiB aggregate scan budgets, 16 recursion
levels, 1,000 files, four scan threads and sixteen queued scans. Clamd's scan
budget is 20 seconds inside Robin's 30-second client deadline. Saturation and
transport/scan errors must defer mail, not count as clean. The decoded/archive
budgets are distinct from the raw MIME message limit.

Encrypted archives/documents and scan-limit heuristic detections are rejected
under the antivirus policy; this is intentional loss of encrypted-attachment
compatibility, not proof those files contain malware. Do not silently disable
these alerts to bypass a large or encrypted message. An alternative quarantine
or encrypted-file exchange workflow requires an explicit policy change.

FreshClam checks hourly. Health requires the running daemon to report loaded
signature metadata no older than 48 hours, rejects missing/invalid/future
timestamps, and assumes the image's UTC clock. An unhealthy result raises an
operational condition; it does not automatically restart the container or
itself block every scan. Monitor that condition and stop intake if signatures
cannot be refreshed within policy. Clamd and FreshClam file logs rotate at
10 MiB; retain exported logs through the host's log policy.

The bounded Docker regression uses a tiny synthetic signature database and
actual clamd to test stream/expanded-file-count/encrypted-metadata rejection.
It cannot establish current production signatures, real engine reload memory,
malware coverage or sustained scan throughput; rehearse those on the sized host.

## Certificate renewal

The mail hostname must have matching forward/reverse DNS and a CA-issued chain.
Obtain certificates through your ACME/DNS provider; port-25 mail handling does
not itself serve HTTP-01. Keep renewal automation separate from the application.

Use a dedicated certificate directory rather than mounting just individual
files: single-file bind mounts can keep pointing to an old inode after renewal.
Avoid symlinks into unmounted ACME archive directories. Stage the renewed chain
and matching PKCS8 key, check hostname/expiry/key correspondence with OpenSSL,
then replace both together during a planned restart. Keep previous files for
rollback; do not change keys mid-handshake or leave a partial pair live.

```bash
openssl x509 -in /etc/robin/mail-tls/fullchain.pem -noout -checkhost mail.example.com
openssl x509 -in /etc/robin/mail-tls/fullchain.pem -noout -checkend 604800
# Compare the two public-key digests:
openssl x509 -in /etc/robin/mail-tls/fullchain.pem -pubkey -noout |
  openssl pkey -pubin -outform DER | openssl dgst -sha256
openssl pkey -in /etc/robin/mail-tls/privkey.pem -pubout -outform DER |
  openssl dgst -sha256
# After verified replacement, reload startup-loaded mail certificates
# (suite-imap-proxy instead of suite-dovecot with the Cyrus backend).
# Use the complete reviewed production Compose chain:
docker compose --project-directory .suite restart suite-robin suite-dovecot
```

Both production mailbox backends mount the complete TLS directory. Existing
Cyrus proxies must be recreated once to adopt that mount instead of the former
individual file binds; subsequent atomic file replacement is visible on reload.
For a verified matching pair, `nginx -t` followed by `nginx -s reload` inside
`suite-imap-proxy` reloads the Cyrus proxy certificate without restarting Cyrus.
Robin still requires a restart for startup-loaded certificates.

Validate the served chain and hostname externally on SMTP STARTTLS, SMTPS and
IMAPS after renewal; alert before expiry and on renewal/restart failure.
Webmail/Admin HTTPS certificates and the suite gateway's internal CA are separate
identities. Update trusted proxy CA files intentionally, never disable upstream
verification to hide a renewal problem.

## Monitoring and remaining acceptance

Set `POSTMASTER_ADDRESS` to a monitored mailbox or alias before starting the
production Dovecot backend. The entrypoint accepts an unquoted ASCII mailbox
address; provision its destination through the normal account/alias workflow.
The demo-only default is `postmaster@localhost`. Production Compose requires an
explicit value, and preflight rejects the localhost default or a running
container that has not adopted the reviewed value. Cyrus does not consume this
Dovecot LMTP setting.

Alert on disk/inode exhaustion, queue growth/age/dead items, delivery failures,
database/scanner outages, backup age/failure and certificate expiry. Container
log rotation in the production overlay bounds Docker stdout logs, **not**
application files under `log/`; configure host retention/logrotate for those too.
The Ansible new-install example installs `logrotate` and the policy in
`examples/ansible/templates/logrotate.j2`. For a manual `/opt/robin` installation:

```bash
sed 's|{{ robin_suite_install_dir }}|/opt/robin|g' \
  examples/ansible/templates/logrotate.j2 |
  sudo tee /etc/logrotate.d/robin-suite >/dev/null
sudo chmod 644 /etc/logrotate.d/robin-suite
sudo logrotate --debug /etc/logrotate.d/robin-suite
```

Change the replacement path for another installation directory. The policy
retains 14 rotations, compresses old logs, and checks for 50 MiB files whenever
the host's logrotate scheduler runs; this is not a continuous disk-size ceiling.
Verify that scheduler is enabled. `copytruncate` keeps existing writers attached
but can lose log lines during its copy/truncate window; it never handles message
payloads. PostgreSQL's production command uses a stable `postgresql.log` and
delegates rotation to this policy. Its startup wrapper gives the dedicated
`log/postgres` directory and active file to the image's `postgres` user, with
directory mode 0750, before the upstream entrypoint drops privileges. Review
old date-named PostgreSQL logs
separately when upgrading; no historical logs are deleted automatically.
ClamAV retains its own configured rotation and Robin uses its Log4j policy.

Robin's suite Log4j configuration keeps pipeline logging at WARN, startup and
structured SMTP outcomes at INFO, rolls at 50 MB/daily, and prunes matching
compressed archives after 14 days or above 1 GB at rollover. Existing cache
volumes retain their old `log4j2.xml`: replace that cache file explicitly during
maintenance to adopt the new policy; it is not a config-store JSON row.
Do not prune pending payloads with age-only filesystem cleanup.

Runtime database roles still have CREATE rights for startup migrations; Admin's
agent/installer have Docker-socket privilege. Production management APIs require
the shared Basic credential, except minimal liveness, and can expose effective secrets. Their private HTTP
transport still requires network isolation. Treat network
membership, host access and reverse-proxy configuration as privileged.

Production acceptance remains a separate phase: fresh-host restore drill with
mail, TLS renewal, inbound/submission/relay-boundary checks, durable queue outage
recovery, and deployment-specific MX/PTR/SPF/DKIM/DMARC/signing provisioning.

## Recovery tooling checks

Run refusal/checksum/unit checks on Linux without touching a deployment:

```bash
PYTHONDONTWRITEBYTECODE=1 python3 .suite/tests/test_recovery.py
```

The opt-in Docker drill creates a uniquely named disposable PostgreSQL/mail
fixture, seeds a queue record and payload plus a mailbox owned by 5000:5000,
takes a cold snapshot, restores it with the saved image IDs, and checks restored
contents and ownership. It removes only its own fixture containers and volumes.
Pre-pull `alpine:3.23` and `postgres:18-alpine`, then run on a local Linux Docker
host with sufficient disk space:

```bash
ROBIN_RECOVERY_DOCKER_TEST=1 PYTHONDONTWRITEBYTECODE=1 python3 .suite/tests/test_recovery.py
```

This small rehearsal is not the full production suite acceptance or a live
backup of your mail installation.
