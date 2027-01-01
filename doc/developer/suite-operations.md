# Suite operations and recovery

The suite is a production-oriented baseline, not a guarantee that an arbitrary
host is production-ready. Use a dedicated Linux Docker host, a reviewed Git
release, trusted image pins and the [deployment examples](../../examples/docker-compose/README.md).
Never run the fault-injection `.integration/` tests against this deployment.

In this guide, run every `docker compose` command in the `.suite` folder, where
Compose finds the files that `COMPOSE_FILE` names in `.suite/.env`, and everything
else from the checkout root, unless a block changes the folder itself.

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
| Copies of mail, with the S3 overlay | `S3_DATA_DIR` or the `suite-garage-data` named volume (objects and their index) |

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

## Compose commands while GitHub is unreachable

The suite includes Robin Admin's Compose files from its GitHub repository, at
the tag of `ROBIN_ADMIN_VERSION`, and Compose asks GitHub for that tag at every
command. While GitHub does not answer, the containers keep running and Docker
restarts them, but every `docker compose` command for the suite fails with
`unable to access 'https://github.com/transilvlad/robin-admin.git/'`, those of
a failover or a restore included. Keep a checkout of that tag on each host
before it is needed:

```sh
git clone --depth 1 --branch v<ROBIN_ADMIN_VERSION> https://github.com/transilvlad/robin-admin.git /opt/robin-admin
```

and name its two files in `.suite/.env`, then or once GitHub is unreachable:

```dotenv
ROBIN_ADMIN_COMPOSE_FILE=/opt/robin-admin/docker-compose.yaml
ROBIN_ADMIN_SUITE_COMPOSE_FILE=/opt/robin-admin/docker-compose.suite.yaml
```

The files are the same ones, so Compose recreates no container. Check out the
new tag there whenever `ROBIN_ADMIN_VERSION` changes. On a host without a
checkout, Compose's own copy from its last command is in
`~/.cache/docker-compose/git` of the user who ran it.

## Cold backup

`.suite/recovery.py` provides an explicit maintenance-window snapshot. It requires
root, Python 3.11+, the local default Docker context, Git and Docker Compose
2.38.2 or later. It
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
Logs and the Docker socket are excluded; of the logs, only each folder's
owner and mode are recorded. This is a **cold physical PostgreSQL
snapshot**, not a portable logical dump. It also saves actual runtime images,
image IDs, the Git revision, deployment inputs and previously running services.
It does not rely on an image's mutable tag still pointing to the same build.
The current Compose inputs must match the containers' recorded configuration
hashes, whichever user started the suite: Robin Admin's gateway mounts the suite's
own `etc/admin-gateway/Caddyfile`, not the copy in that user's Compose cache. With
the installer profile enabled, set `MODULE_INSTALLER_POLICY` to an absolute path
for the same reason. Take the backup **before** editing deployment settings. Missing mounted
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
   configs/secrets before configuration resolution. Extract as root with
   `--numeric-owner`, as below: the owners and modes decide which service can
   read each secret. Review `.env` paths;
   relocate `MAIL_TLS_DIR`
   to an empty dedicated directory on the new host if needed. Keep the same
   mounted basenames and service/target mapping. Copy the file-backed secrets
   and retain the original encryption keys; do not run `init-secrets.sh` first.
3. Run the recovery command below. Existing deployment files/directories must
   match the snapshot; existing mail/database/queue data must be empty.
   The tool restores TLS and data mounts, named volumes and saved images, and
   creates the log folders that are missing, owned as they were, but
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
sudo tar --numeric-owner -xpf /srv/restore/deployment.tar -C /opt/robin/.suite
sudo chmod 600 /opt/robin/.suite/.env
cd /opt/robin
sudo python3 .suite/recovery.py restore /srv/restore --confirm-fresh-target

# A new host has no suite network yet, and Compose does not create it.
docker network inspect suite >/dev/null 2>&1 || docker network create suite

# Only when the restore says the snapshot does not record the log folders, as
# one taken with 2.2.0 or earlier does not: create them as init-suite.sh does.
sudo mkdir -p log/{postgres,postgres-standby,clamav,clamav-2,rspamd,rspamd-2,robin,dovecot,cyrus,imap-proxy,roundcube}
sudo chown 11333:11333 log/rspamd log/rspamd-2

# Use the exact old runtime images. The image lock suppresses builds and pulls.
# Include the production overlay only if it was used by the original deployment.
cd .suite
docker compose -f docker-compose.yaml -f docker-compose.override.yaml \
  -f docker-compose.production.yaml -f /srv/restore/images.yaml \
  config --quiet
docker compose -f docker-compose.yaml -f docker-compose.override.yaml \
  -f docker-compose.production.yaml -f /srv/restore/images.yaml \
  up -d --no-build --pull never --wait --wait-timeout 600
```

The bootstrap Alpine image is not a saved persistent runtime: pre-pull the
reviewed image on the target. Pin remote Admin Compose includes to the recorded
release too; an image archive alone does not replace those source definitions.
Do not restore to a new PostgreSQL major version. A physical backup is tied to
its platform and database binary version; recover the old deployment first and
perform a separate logical migration/`pg_upgrade` later.

The volumes a restore creates do not carry Compose's labels. Compose 5 therefore
leaves them in place on `docker compose down --volumes`; remove them by name
(`docker volume ls`) when a restored deployment is really to be deleted.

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
not fail with it, such as a network share or another machine's disk. To cover
the host without such storage, [copy the backups to S3](#copying-backups-to-s3)
and run [the standby on another host](#a-standby-on-another-host). Message
bodies and mailboxes are files: keep taking cold backups for them.

Replication is asynchronous. In an unplanned failover the standby can miss the
transactions of the last moments before the primary failed, so a message Robin
accepted just then can lose its queue row. Robin keeps its message files until
the hourly [queue file sweep](../features/queue.md#queue-unavailable) removes
them a day later; look for them in `<storage.path>/queue` during that day. For
a planned switchover, stop the primary first: PostgreSQL sends the standby all
of its WAL as it stops.

Cold backups leave the pgBackRest repository out: it is a backup already, and
restoring an older copy of it would replace the backups taken since. A
database restored from a cold backup, though, carries on from the moment of the
snapshot and writes WAL under the names of WAL the repository already holds
from after it: archiving fails with `already exists in the repo1 archive with a
different checksum`, and the WAL waits in the data volume. So after restoring a
cold backup with the overlay, before PostgreSQL starts, either:

- keep the snapshot's database and give it a new repository: set
  `POSTGRES_BACKUP_DIR` to a new, empty directory and, with
  [S3](#copying-backups-to-s3), `POSTGRES_S3_PATH` to a new path; then create
  the stanza and take full backups as when [enabling](#enabling) it; or
- restore the database from the repository instead, to the moment of the
  snapshot or later, as in [restoring to a point in time](#restoring-to-a-point-in-time).

Either way, [rebuild the standby](#rebuilding-the-standby), which the snapshot
restored as it was.

### Enabling

1. Create the replication password; existing secrets are not rotated:

   ```bash
   sudo bash .suite/init-secrets.sh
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
   in the reviewed [image lock](#production-preflight) for both `suite-postgres` and
   `suite-postgres-standby`, with the commit of this checkout as its
   `sourceRevision`.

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
   the password in `secrets/postgres_replication_password`, logging
   `Replication role replicator is ready`, and from then on keeps the standby's
   replication slot, logging `Created replication slot suite_standby` when it
   creates it. The standby logs in only as `replicator`, and copies the database
   on its first start:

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
  waits in the data volume until `POSTGRES_ARCHIVE_QUEUE_MAX` of it waits, and
  then pgBackRest drops it, logging `dropped WAL file` for each, and
  tells PostgreSQL it was archived, so `pg_stat_archiver` looks healthy again.
  `pgbackrest check` tests the whole path.
- The file `/var/lib/postgresql/pgbackrest-archive-gap` in `suite-postgres`. It
  appears when WAL was dropped and says since when: the archive then has a gap that
  point-in-time recovery cannot cross. PostgreSQL also warns about it at every
  start. The file is in the data volume, so it stays with the former primary when
  you [fail over](#failing-over-to-the-standby). Once the repository works again,
  take a full backup and remove the file:

  ```bash
  docker compose exec suite-postgres test ! -e /var/lib/postgresql/pgbackrest-archive-gap || echo "ALERT: WAL archive gap"
  ```

  An idle suite writes a 16 MB segment every `POSTGRES_ARCHIVE_TIMEOUT` (60
  seconds), about 1 GB an hour, and a busy one more. `.env.example` sets
  `POSTGRES_ARCHIVE_QUEUE_MAX=16GB`, about 17 hours; without the setting it is
  4GB, about 4 hours. Set it to the longest outage of the backup storage you must
  ride out, and keep that much space free on the data volume.
- The primary's container log: a warning that postgres cannot write to
  `/var/lib/pgbackrest` means archiving and backups fail until it can. The
  primary keeps the standby's slot, and with S3 pushes WAL there, in background
  jobs: `replication-role.sh stopped with status` or
  `pgbackrest-archive-s3.sh stopped with status` means one failed, and it is
  started again within 5 minutes.
- `pg_stat_replication` on the primary: the standby should be `streaming`. A
  standby that stops for longer than `POSTGRES_MAX_SLOT_WAL_KEEP_SIZE` (8GB) of
  writes loses its slot: PostgreSQL invalidates it, and the standby replays WAL
  from the archive only. Within a minute the primary creates the slot again,
  logging `Replication slot suite_standby was invalidated`, and the standby
  streams once it has caught up from the archive. If it still does not, [rebuild
  it](#rebuilding-the-standby).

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

2. Swap the two volume names in `.suite/.env`, so that `POSTGRES_DATA_VOLUME`
   names the volume the standby ran on, and start PostgreSQL on the promoted
   data. On a first failover:

   ```dotenv
   POSTGRES_DATA_VOLUME=postgres-standby-data
   POSTGRES_STANDBY_VOLUME=postgres-data
   ```

   The next failover swaps the two lines back, so look before you edit:
   `docker compose config --environment | grep -E '^POSTGRES_(DATA|STANDBY)_VOLUME='`
   prints the names in use, and nothing for one still at its default. Left
   as they were, PostgreSQL starts on the former primary's data. On an empty
   volume it does not start while the repository holds a database, and logs
   `Not creating a database`.

   ```bash
   docker compose up -d --wait suite-postgres
   docker compose exec -u postgres suite-postgres pgbackrest check
   docker compose exec -u postgres suite-postgres pgbackrest backup --type=full
   ```

   The full backup is required, above all if the former primary had left WAL out
   of the archive: its `pgbackrest-archive-gap` file is in its own volume, so the
   promoted database does not warn of a gap from before the failover, and only a
   new full backup closes it.

   With [S3](#copying-backups-to-s3), take a full backup there too: WAL still
   waiting in the former primary's S3 queue never reaches S3, so the S3 archive
   has a gap.

   ```bash
   docker compose exec -u postgres suite-postgres pgbackrest backup --repo=2 --type=full
   ```

3. [Rebuild the standby](#rebuilding-the-standby). It refuses to start on the
   former primary's data.

In the drill `.suite/tests/test_postgres_replica.py`, which runs these steps
without Robin, the standby was promoted within 3 seconds of the primary being
killed, and PostgreSQL took writes on the swapped volumes within 12 seconds;
the time to notice the failure and run the steps comes on top.

### Rebuilding the standby

The standby refuses to start on data that is not a standby's, and does not
follow a primary whose history was undone. Once its data is no longer needed,
remove its volume and start it, and it copies the database again. The volume
is the one `POSTGRES_STANDBY_VOLUME` names: after a failover
`suite-postgres-data`, and after the next, which swaps the two lines back,
`suite-postgres-standby-data`. Docker refuses to remove a volume that a
container, such as `suite-postgres`, still uses. On the host that runs the
standby:

```bash
docker compose rm -sf suite-postgres-standby
standby_volume="$(docker compose config --environment | sed -n 's/^POSTGRES_STANDBY_VOLUME=//p')"
docker volume rm "suite-${standby_volume:-postgres-standby-data}"
docker compose up -d --no-deps suite-postgres-standby
```

### Restoring to a point in time

To undo a mistake, such as a deleted table, restore the database as it was
just before it. Stop the whole suite, restore, and start PostgreSQL alone.
PostgreSQL answers, and passes its healthcheck, while it still replays the
archive, and pgBackRest backs up only a primary, so wait until it takes writes
before taking a new full backup:

```bash
docker compose stop
docker compose run --rm --no-deps suite-postgres pgbackrest \
  restore --delta --type=time --target="2026-12-14 09:30:00+00" --target-action=promote
docker compose up -d --no-deps suite-postgres
until docker compose exec -T -u postgres suite-postgres psql -XAtc 'SELECT NOT pg_is_in_recovery()' 2>/dev/null | grep -qx t; do sleep 5; done
docker compose exec -u postgres suite-postgres pgbackrest backup --type=full
```

The standby still holds the history the restore undid: [rebuild
it](#rebuilding-the-standby) before starting the rest.

Queue rows come back as they were at the target time, while message files stay
as they are now. Messages accepted since have files but no rows, and Robin
removes such files once they are a day old: before starting Robin, copy each
node's queue folder (`<storage path>/queue`) aside to recover them from. Rows
for messages delivered since come back without their files, which delivery
removed, so they cannot be sent again; delete them from the queue once Robin
runs. Then start the rest:

```bash
docker compose up -d
```

### Copying backups to S3

`.suite/docker-compose.postgres-s3.yaml` adds a second pgBackRest repository in
S3-compatible object storage: a store you run yourself, such as MinIO, Garage
or Ceph's object gateway, on another machine or site, or a cloud's, such as
Amazon S3. WAL is archived to the local repository and then copied to S3, and
backups are taken to each. pgBackRest encrypts what it stores there; keep the
passphrase with the other secrets, since the copy cannot be restored without
it. The S3 copy is optional: the local repository and the standby on this host
never depend on it.

1. Create a bucket and an access key that may read and write it, and write the
   key and a passphrase to a file only the operator can read:

   ```ini
   [global]
   repo2-s3-key=<access key ID>
   repo2-s3-key-secret=<secret access key>
   repo2-cipher-pass=<output of: openssl rand -base64 48>
   ```

2. Add the overlay after `docker-compose.postgres-replica.yaml` in
   `.suite/.env`, with the store's address. pgBackRest reaches S3 only over
   HTTPS. For a store whose certificate comes from a private CA, set
   `POSTGRES_S3_CA_FILE` to that CA's certificate in PEM, and pgBackRest
   trusts it alone; no change to the image is needed. Without it, the empty
   `secrets/postgres_backup_s3_ca` that `init-secrets.sh` creates applies, and
   pgBackRest trusts the public CAs the image carries, as for Amazon S3. For a
   self-hosted store:

   ```dotenv
   COMPOSE_FILE=...:docker-compose.postgres-replica.yaml:docker-compose.postgres-s3.yaml
   POSTGRES_BACKUP_S3_FILE=/etc/robin/pgbackrest-s3.conf
   POSTGRES_S3_CA_FILE=/etc/robin/s3-ca.crt
   POSTGRES_S3_ENDPOINT=s3.backup.internal.example
   POSTGRES_S3_PORT=9000
   POSTGRES_S3_REGION=us-east-1
   POSTGRES_S3_BUCKET=robin-backups
   ```

   The region is the one the store is configured with: `us-east-1` unless
   changed for MinIO, `s3_region` for Garage. Requests name the bucket in their
   path; for a store that takes it only as a host name, set
   `POSTGRES_S3_URI_STYLE=host`. For Amazon S3, set `POSTGRES_S3_ENDPOINT` to
   the region's endpoint, such as `s3.eu-west-1.amazonaws.com`, with that
   region, and leave out `POSTGRES_S3_PORT`.

3. Restart PostgreSQL, create the stanza in the new repository and take a full
   backup there; then add `--repo=2` copies of the two cron lines:

   ```bash
   docker compose up -d suite-postgres suite-postgres-standby
   docker compose exec -u postgres suite-postgres pgbackrest stanza-create
   docker compose exec -u postgres suite-postgres pgbackrest check
   docker compose exec -u postgres suite-postgres pgbackrest backup --repo=2 --type=full
   ```

`stanza-create` and `check` need both repositories, so run them while S3 can be
reached. A refused certificate shows there as a TLS error from `repo2`. When
the S3 file is not a non-empty file, or the CA file is neither empty nor PEM
certificates, the container log says so at start: PostgreSQL and the standby
run without the S3 copy, while a `pgbackrest` command through
`docker compose run` stops.

PostgreSQL's `archive_command` stores each WAL segment in the local repository
and then queues a copy in `pgbackrest-s3-queue` on the data volume, which
`suite-postgres` pushes to S3 in the background, oldest first. pgBackRest's own
`archive-push` writes to every repository in turn, and while one cannot be
reached, the others get about one segment per connection timeout (a minute);
in a test, that left the local archive behind and then dropped WAL from both
repositories. With the queue, an S3 outage holds back only the S3 copy:

- `pg_stat_archiver` reports only the local repository.
- The primary's container log warns `Cannot push ... to the S3 repository`
  every few minutes while S3 fails, with pgBackRest's reason. The push runs in
  the background and is started again whenever it stops, which the log reports
  as `pgbackrest-archive-s3.sh stopped with status`.
- The queue holds up to `POSTGRES_S3_QUEUE_MAX` (4GB) of WAL, on top of
  PostgreSQL's own. Past that, new WAL is left out of the S3 copy, and
  PostgreSQL's log says `dropped ... from the S3 copy` for each segment. The
  S3 archive then has a gap: take a full backup there once S3 is back. The
  local archive has none. The limit is digits and `MB`, `GB` or `TB`; the
  container log reports any other value at start, and 4GB applies.
- `pgbackrest info` shows each repository's newest WAL; during normal
  operation the S3 one trails the local one by seconds. Alert when WAL waits
  in the queue longer than ten minutes, which this lists:

  ```bash
  docker compose exec suite-postgres find /var/lib/postgresql/pgbackrest-s3-queue -type f -mmin +10
  ```

In the drill, with the S3 endpoint down and its push killed once, PostgreSQL
kept archiving every segment to the local repository, and the queue emptied
within seconds of S3 coming back.

### A standby on another host

`.suite/docker-compose.postgres-remote-standby.yaml` runs the standby on a
second host, so losing the primary's host loses neither the database nor its
history. The standby streams from the primary over TLS, verified against the
primary's CA, and fetches older WAL from the S3 repository, since its host has
no copy of the primary's local one.

1. On the primary's host, enable [TLS](robin-suite.md#postgresql-tls) with a certificate that
   also names the host the standby connects to, and publish PostgreSQL on a
   private address; without the certificate, PostgreSQL refuses to start. The
   overlay starts the standby only when it is named, so `docker compose up -d`
   starts none here. It does not stop one that already runs on this host:
   remove that one before the other host's starts
   (`docker compose rm -sf suite-postgres-standby`). The two would share the
   replication slot, and the second waits, logging
   `replication slot "suite_standby" is active`.

   Through that port, PostgreSQL takes only TLS, refuses the `postgres`
   superuser, and asks every other role for its password, so allow only the
   standby's host, and any [Robin node](#adding-a-robin-node) added there, to
   reach it. Docker publishes ports past the host's firewall: it forwards them
   before the INPUT rules that ufw and firewalld manage, so a rule there does
   not stop anyone. Set `POSTGRES_PUBLISH_ADDRESS` to an address only the
   private network reaches, such as one on a VLAN or WireGuard interface, never
   `0.0.0.0`, and filter in Docker's `DOCKER-USER` chain, for example:

   ```bash
   iptables -I DOCKER-USER -p tcp -m conntrack --ctorigdst 10.0.0.5 --ctorigdstport 5432 ! -s 10.0.0.6 -j DROP
   ```

   where 10.0.0.6 is the standby's host. Keep the rule across reboots, as your
   distribution does for iptables rules.

2. On both hosts, use the same suite files and add the overlay after
   `docker-compose.postgres-s3.yaml`. Copy `secrets/postgres_replication_password`,
   the S3 files and the other suite secrets, which the suite there needs after a
   failover, but not `secrets/postgres_password`: the standby logs in only as
   `replicator`, and PostgreSQL keeps the superuser's password in the database
   it copies. Let `init-secrets.sh` create a different one there. Each host
   names its own certificate and key, from the same CA: the standby's host
   needs them once it is promoted, as PostgreSQL there refuses to start
   without them. On the primary's host:

   ```dotenv
   COMPOSE_FILE=...:docker-compose.postgres-tls.yaml:docker-compose.postgres-replica.yaml:docker-compose.postgres-s3.yaml:docker-compose.postgres-remote-standby.yaml
   POSTGRES_TLS_CERT_FILE=/etc/robin/postgres/server.crt
   POSTGRES_TLS_KEY_FILE=/etc/robin/postgres/server.key
   POSTGRES_PUBLISH_ADDRESS=10.0.0.5
   POSTGRES_PRIMARY_HOST=db1.internal.example
   POSTGRES_PRIMARY_CA_FILE=/etc/robin/postgres-ca.crt
   ```

   with the S3 settings of [Copying backups to S3](#copying-backups-to-s3).
   The standby's host takes the same lines, with its own certificate, key and
   address.

3. On the standby's host, with an empty `POSTGRES_BACKUP_DIR`, start only the
   standby; on the primary, check that it streams over TLS:

   ```bash
   # A new host has no suite network yet, and Compose does not create it.
   docker network inspect suite >/dev/null 2>&1 || docker network create suite
   docker compose up -d --no-deps suite-postgres-standby
   docker compose exec -u postgres suite-postgres psql -c 'SELECT application_name, usename, state, ssl FROM pg_stat_replication JOIN pg_stat_ssl USING (pid)'
   ```

   `suite_standby | replicator | streaming | t` means it follows the primary
   over TLS. This standby reads older WAL only from S3, so while S3 cannot be
   reached, it takes minutes after each start before it streams. On the
   standby's host, run preflight with `--standby-host` and no database or
   runtime evidence: it checks the standby alone, and that nothing else of the
   suite, above all no `suite-postgres`, runs there. Render the Compose model it
   reads with `--profile remote-standby`, the profile the standby's service is
   in, and give `suite-postgres-standby` an entry with a `version` in the
   [image lock](#production-preflight):

   ```bash
   (umask 077; mkdir -p ~/preflight)
   docker compose --profile remote-standby config --format json > ~/preflight/compose.json
   docker inspect $(docker ps -aq) > ~/preflight/containers.json
   python3 preflight.py --standby-host --compose-json ~/preflight/compose.json \
     --image-lock ~/preflight/image-lock.json --containers-json ~/preflight/containers.json
   ```

When the primary's host is lost, promote the standby and run PostgreSQL there.
Docker restarts the old primary's containers when its host comes back, so first
make sure it cannot rejoin the network while its suite runs: two primaries
would each take mail and write to the same S3 repository. On the standby's
host, swap the volumes as in a local failover, set
`POSTGRES_PUBLISH_ADDRESS` to this host's address, and start PostgreSQL. The
`.env` copied from the primary's host names the volumes as that host last had
them, already swapped if it has failed over before, so read the two names
before you swap them. This host's local repository is empty, so create the
stanza there and take full backups to both repositories:

```bash
docker compose exec -u postgres suite-postgres-standby psql -c 'SELECT pg_promote()'
docker compose stop suite-postgres-standby
# .suite/.env: swap the values of POSTGRES_DATA_VOLUME and POSTGRES_STANDBY_VOLUME, and set
# POSTGRES_PUBLISH_ADDRESS=<this host's address>
docker compose up -d --no-deps --wait suite-postgres
docker compose exec -u postgres suite-postgres pgbackrest stanza-create
docker compose exec -u postgres suite-postgres pgbackrest backup --repo=1 --type=full
docker compose exec -u postgres suite-postgres pgbackrest backup --repo=2 --type=full
```

Then start the rest of the suite on this host with `docker compose up -d`.
The standby carries PostgreSQL alone, so that suite has its users, domains and
queue records but none of the files the lost host kept. Keep the mail
certificate and, in production, the DKIM keys of
`.suite/etc/rspamd/production/local.d/dkim` on this host with the secrets: without
the keys, submitted mail is deferred, and Robin logs
`Required Rspamd DKIM signature is missing`. Mailboxes start empty, and queued
messages have records without their bodies: those files are only on the lost
host's storage and in its [cold backups](#cold-backup). Robin does not try
those messages. Each shows `451 4.3.0 Message file is missing` in the queue and
is delivered once its file is back in `store/robin/queue`; one that stays
without it is returned to its sender when it expires, or sooner when bounced
from Admin's queue page.

Before the old primary's host rejoins, stop its suite (`docker compose stop`).
To make it the new standby, swap the hosts' addresses in both `.env` files and,
once the old data is no longer needed, [rebuild the standby](#rebuilding-the-standby)
there. Replication is asynchronous, so a failure can lose the last moments'
transactions.

A whole-site restore needs only the S3 repository and its secret file: on a new
host with the suite files and the overlays, restore into the empty data volume
and start PostgreSQL:

```bash
docker compose run --rm --no-deps suite-postgres pgbackrest restore --repo=2
docker compose up -d --no-deps suite-postgres
```

Add `--type=time --target=...` to stop at a point in time. Then, once it takes
writes, as after a [point-in-time restore](#restoring-to-a-point-in-time),
create the stanza and take full backups as after a failover.

After any point-in-time restore, [rebuild the standby](#rebuilding-the-standby)
on its host too: it still holds the history the restore undid.

## Keeping a copy of mail in S3

Robin can keep a copy of every message it receives as an object in an S3
compatible store ([S3 Storage](../features/s3.md)). The suite ships this off:
`.suite/cfg/s3.json5` has `enabled: false`, and no store runs.

`.suite/docker-compose.s3.yaml` runs one for you: [Garage](https://garagehq.deuxfleurs.fr/),
a self-hosted S3 compatible store, as a single node on this host. Only Robin
can reach it, on a network of its own that leads nowhere else, and it publishes
no port. A single node keeps one copy of each object, so this is a second copy
of your mail on the same host, not a backup: put `S3_DATA_DIR` on other storage
and back it up like the mailboxes. The folder holds the objects and their
index together, and neither is of use without the other. Copy it with the
store stopped, as `recovery.py backup` does: a copy of a running store is not
consistent.

### Enabling

1. Rerun `sudo bash .suite/init-secrets.sh` (without `sudo` on Docker Desktop).
   It creates `secrets/s3_access_key`, `secrets/s3_secret_key` and
   `secrets/garage_rpc_secret`, and changes no existing value.
2. In `.suite/.env`, set `S3_DATA_DIR` to a folder with room for the mail, which
   belongs to root. Left empty, the store keeps everything in the
   `suite-garage-data` Docker volume. For production, set `GARAGE_SUITE_IMAGE`
   to a release-specific tag and `GARAGE_IMAGE` to the Garage release you
   reviewed, and add `suite-garage` to the image lock, which preflight requires
   of every service.
3. Add the overlay at the end of `COMPOSE_FILE` in `.suite/.env`, keeping the
   files already there:

   ```dotenv
   COMPOSE_FILE=...:docker-compose.s3.yaml
   ```

   Then build and start the store and recreate Robin, leaving the other
   services as they are:

   ```bash
   docker compose build suite-garage
   docker compose up -d --no-deps suite-garage suite-robin
   ```

   The first start gives the node its role and creates the bucket
   (`S3_BUCKET`, `robin-mail` unless set) and Robin's key, which may write to
   the bucket and nothing else. `suite-garage` turns healthy once that is done.
   Nothing is stored yet.
4. In Robin Admin, or in the config store, change `s3.json5`:

   ```json5
   enabled: true,
   accessKey: "{$secret:S3_ACCESS_KEY}",
   secretKey: "{$secret:S3_SECRET_KEY}",
   ```

   The overlay gives Robin both values as secret files, so the keys are never
   written in the configuration. Set the two references only with the overlay
   applied: Robin refuses a configuration that names a secret it was not given.
   From then on every start of Robin needs the overlay. Add it to any command
   that lists its Compose files itself, such as those of
   [Fresh-host restore](#fresh-host-restore), and to the include list of
   `examples/docker-compose/compose.yaml` if you start the suite through it.
   With the Ansible example, add it to `COMPOSE_FILE` in `env.j2` as well: a
   rerun of the playbook refuses a `.env` that differs from its template.
5. Send a message and check that it arrived:

   ```bash
   docker exec suite-garage garage bucket info robin-mail
   ```

   `Objects` counts the stored messages. A message whose copy has not been
   stored yet is in Robin's queue under the protocol `s3`, with the reason.

The shipped `s3.json5` uses mode `async`: mail is accepted whether or not the
store is up, and the copies are stored from the queue once it is. Robin starts
without waiting for the store for the same reason.

### Reading the copies

Robin's key only writes. To read or list the objects, make a key of your own
for the tool you use:

```bash
docker exec suite-garage garage key create reader
docker exec suite-garage garage bucket allow --read robin-mail --key reader
```

The store answers on `object-store:3900` on the `suite-s3` network, in the
region `garage`, with the bucket named in the path. A tool that reads it joins
that network; publish no port for it on a public address.

The bucket Robin writes to is named twice: `S3_BUCKET` creates it and
`s3.json5` uses it. Change both or neither. The store's region is `garage`.

To replace Robin's key, write new values to `secrets/s3_access_key` (`GK` and
24 hexadecimal characters) and `secrets/s3_secret_key` (64 hexadecimal
characters), then recreate both services. A new secret under the old access
key is not taken: the store keeps the key it imported first.

### Turning it off

Set `enabled: false` in `s3.json5`. Copies already queued are still stored. To
remove the store as well, first set `accessKey` and `secretKey` back to `""`,
then take the overlay out of `COMPOSE_FILE` and run
`docker compose up -d --remove-orphans`. The objects stay in `S3_DATA_DIR` or
the volume until you remove them.

### A store elsewhere

For a store you already run, or a cloud's, leave the overlay's `suite-garage`
out: give `suite-robin` the two key files as the overlay does, in a Compose
file of your own, and set `endpoint`, `region` and `bucket` in `s3.json5`.
Robin checks an `https://` endpoint's certificate against the JVM's trusted
roots.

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
   snapshot, or, where `recovery.py backup` refuses, a
   [cold copy](#when-the-backup-refuses-before-the-upgrade). Confirm that it exists
   off-host before changing state.
2. Change to the reviewed source/image release without discarding local
   configuration or operator edits. Do not use forced Git resets. Keep secrets
   stable unless credential rotation is intentionally coordinated.
3. Rerun `sudo bash .suite/init-secrets.sh` before starting the new release
   (without `sudo` on Docker Desktop). It creates
   only the secret files the release adds, such as
   `secrets/robin_admin_dkim_api_key` and `secrets/robin_admin_ingest_api_key`,
   and never changes existing values. It also lets Robin Admin read the two
   Rspamd controller password files; until it has run as root, Admin's Rspamd
   pages are refused by the controller. It
   also gives each file to the
   [container user that reads it](robin-suite.md#credentials-and-database-roles).
   Installations that worked around this with their own `chown` or wider modes
   get the owner's group and mode the script sets; the owner stays. Docker
   does not refuse to start without a secret file: it mounts a new empty
   directory in its place, which the script then refuses; remove that
   directory and rerun the script. Robin with DKIM signing from Robin Admin
   enabled refuses to start until the file holds a key.
4. Compare Compose output without sharing resolved secrets. Build the new Robin
   image with `INCLUDE_CFG=false`; test on a separate host first. Persisted config
   changes go through Admin or an explicit transaction in the config store;
   check base **and per-server overrides**, not just `.suite/cfg`.
5. Start and verify services, then verify mail flow and queue progression before
   admitting live traffic. Health checks only establish process/service health.

This release needs Docker Compose 2.38.2 or later; `docker compose version` shows
yours. [How to install it](robin-suite.md#host-requirements).

Upgrading to this release recreates the containers whose definition changed.
From 2.2.0 those are `suite-admin`, `suite-clamav`, `suite-robin`, the demo's
`suite-rspamd` and production's `suite-roundcube`; from an earlier release, also
`suite-postgres`, `suite-dovecot` and `suite-admin-gateway`:

- `suite-postgres` runs the suite's entrypoint in the demo profile too, which
  gives it its log folder. An existing database starts as before.
- `suite-dovecot` no longer gets an unused volume without a name at `/srv/vmail`,
  which made `recovery.py backup` refuse with "Unconfigured runtime volume".
  Compose carries such a volume over to a recreated container, so tell it not to,
  once, before you start the rest:
  `docker compose up -d --renew-anon-volumes suite-dovecot`. Mail is in
  `store/dovecot`, which this leaves as it is.
- `suite-admin-gateway` mounts `.suite/etc/admin-gateway/Caddyfile`. A gateway
  run from local Admin sources sets `ADMIN_GATEWAY_CADDYFILE` to theirs. Compare
  the file with the release's `caddy/Caddyfile` when `ROBIN_ADMIN_VERSION` changes.
- `suite-admin` gets a longer list of the suite's services,
  `FLEET_SERVICES_BOOTSTRAP_JSON`.
- `suite-clamav` starts through `.suite/etc/clamav/start.sh`, which updates the
  signatures before clamd loads them.
- `suite-robin` and `suite-admin` mount the key Robin's bots post reports with,
  and `suite-admin` the two Rspamd controller passwords. Rerun
  `sudo bash .suite/init-secrets.sh` first, which makes the key and changes no
  existing value: Compose refuses to start a service whose secret file is missing.
- The demo's `suite-rspamd` mounts its generated controller passwords, and
  production's `suite-roundcube` the mail certificate's CA file.

The gateway's `Caddyfile` changed, but not its container's definition, so
Compose leaves a gateway made by 2.2.0 running with the old file: a container
keeps the file it was started with when Git replaces it. Restart it once after
the upgrade, or Robin's report bots fail their TLS handshake with it:

```bash
docker compose restart suite-admin-gateway
```

Robin itself is stricter about outbound TLS in this release, and says so:

- At start it logs a warning for each setting that now sends only over
  verified TLS: relay, proxy rules and `saveLmtp` with `tls: true`, and HTTPS
  webhooks and Stalwart unless `allowSelfSigned` is on. Check Robin's log after
  the first start: mail for a server named there waits in the queue until that
  server offers STARTTLS with a certificate that is trusted and names the
  configured host. [Upgrading with `tls: true`](../user/server.md) has the list.
- Replies of the session and email analysis bots are checked for the name of
  the recipient's MX host as well as for a trusted chain; a reply that does
  not pass stays queued.
- An external scanner stage is passed over after two scans in a row get no
  answer, not after one.
- For a message queued for S3 storage, `bounce` in `s3.json5` alone decides
  whether the sender is notified, also when an administrator bounces it.
- With `service` or `api` naming a Vault secret, Robin does not start until
  Vault gives it: start Vault before Robin.

Moving between Docker Compose 2.x and 5.x recreates containers by itself, even
with unchanged files.

`recovery.py backup` compares every container with the files. Take the backup with
the old files, before the upgrade, or with the new ones once a complete
`docker compose up -d` has recreated all of them. In between, for example
after recreating `suite-dovecot` alone, it refuses with "differs from current
Compose inputs".

With the files of 2.1.0 or earlier, run `recovery.py` from `.suite`
(`cd .suite && sudo python3 recovery.py backup <folder>`), both for the backup
before the upgrade and for a restore that goes back to that release. From another
folder it does not find the Compose files `.env` names, and stops with "set by
COMPOSE_FILE environment variable is invalid".

The submission listener now takes 25 open connections and 150 a minute from one
address, where it took 10 and 30, because webmail submits for every user from one.
An existing installation keeps its stored `server.json5`: set
`submissionConfig.maxConnectionsPerIp` and `maxConnectionsPerWindow` there, through
Admin, if webmail users see refused sends. The listener settings are read at
start, so restart `suite-robin`. Likewise change the host in any
report bot endpoint naming `robin-admin-caddy` to `admin-gateway`.

The suite now ships `scanners.json5`, with external scanners off. An existing
installation gets the file at its next `docker compose up -d`, unless it already has
one, and Robin adds it to the configuration store at its next start, with the
stages and policies it holds. Robin Admin then lists it as Scanners on its Robin
config page; before, external scanners could only be set in the file. From then on
change it there: as with every stored file, an edit of the file on disk is replaced
at the next sync. A `scanners.json5` mounted read-only, as a scanner's own Compose
overlay may do, stays out of the store and is still changed where it comes from.

The same holds for `bots.json5`: an existing installation keeps its DMARC,
TLSRPT and forensic addresses as they are and gets no spam and ham reporting
addresses. To sign the three in to Robin Admin with the suite's key, set
`authType: "bearer"` and `authValue: "{$secret:ROBIN_ADMIN_INGEST_API_KEY}"` on
each, and add the two reporting bots from the new `.suite/cfg/bots.json5`,
through Admin or the config store.

From this release Robin Admin registers the suite's Rspamd itself, as service
`rspamd`, at every start: its name, description and controller addresses are
set again each time, and the controller passwords are read from
`secrets/rspamd_controller_password` and `secrets/rspamd_enable_password`,
which replace passwords typed into Admin. The demo's Rspamd now takes those
generated passwords too, over a controller password saved to its `local.d`
from Admin. Store and training folders set in Admin are kept. A workspace
volume `suite-rspamd-store` made by an earlier release belongs to root; give it
to user 1000 before training, for example with
`docker run --rm -v suite-rspamd-store:/store alpine chown 1000:1000 /store`.

`.suite/cfg` seeds Robin's configuration once, so an upgrade keeps an existing
installation's `rspamd.json5`. A demo installation from before Robin signed with
Robin Admin's keys keeps `dkimSigning` off; to sign, set it as the new
`.suite/cfg/rspamd.json5` does, through Admin or the config store. Installations
whose `rspamd.json5` sets no `keyPath` now read key files from
`/usr/local/robin/cfg/dkim/`; see the
[upgrade note](../features/rspamd.md#robins-own-dkim-signing).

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

The connection counts are kept under new Redis keys, which the earlier version
does not read. While nodes of both versions run, each version counts the
connections per IP of its own nodes only, so an IP may hold up to
`maxConnectionsPerIp` on the old nodes and as many again on the new ones: upgrade
the nodes of a cluster without a long pause between them. `maxTotalConnections`
now limits each node, no longer the cluster.

The demo profile's PostgreSQL now runs `postgres:18` unless `POSTGRES_IMAGE`
names another image, where it ran `postgres:latest`. A later major version keeps
its data in another directory of the volume, so a pull across a major release
started the suite on an empty database. A demo whose database a later major
version already created must set `POSTGRES_IMAGE` to that version in `.env`.

Rollback is not just changing an image tag after schema migrations. If the new
release mutated state, stop it and recover the coherent pre-upgrade snapshot
onto a fresh target. Account for mail accepted since that snapshot: restoring
older data can lose new mail. Keep the newer state for reconciliation, rather
than deleting it. Do not use `down -v`, delete `store/`, or auto-empty a queue.

### When the backup refuses before the upgrade

With the old files, the backup refuses on installations whose `suite-dovecot` has
the unnamed volume. Copy the stopped suite by hand instead, before you change the
checkout. As root, with the checkout in `/opt/robin` and room for the copy in
`/srv/robin-cold`:

```bash
cd /opt/robin/.suite
docker compose --profile "*" stop
install -d -m 0700 /srv/robin-cold
containers="$(docker compose --profile "*" ps --all --quiet)"
for volume in $(docker inspect --format '{{range .Mounts}}{{if eq .Type "volume"}}{{println .Name}}{{end}}{{end}}' $containers | sort -u); do
  docker run --rm --network none -v "$volume:/from:ro" -v /srv/robin-cold:/to alpine:3.23 \
    tar --numeric-owner -cf "/to/$volume.tar" -C /from . || echo "FAILED: $volume"
done
tar --numeric-owner -cf /srv/robin-cold/checkout.tar -C /opt/robin . || echo "FAILED: checkout"
# Folders outside the checkout are not in the copy; copy those with data too:
docker inspect --format '{{range .Mounts}}{{if eq .Type "bind"}}{{println .Source}}{{end}}{{end}}' $containers |
  sort -u | grep -v '^/opt/robin/'
```

Continue only if nothing failed. The copy holds mail, passwords and keys, and is not
encrypted: protect it like a snapshot. `recovery.py restore` does not read it. To go
back to the old release with it, which drops everything received since:

```bash
cd /opt/robin/.suite
docker compose --profile "*" down
cd /
mv /opt/robin /opt/robin-upgraded
install -d /opt/robin
tar --numeric-owner -xpf /srv/robin-cold/checkout.tar -C /opt/robin
for archive in /srv/robin-cold/*.tar; do
  volume="$(basename "$archive" .tar)"
  [ "$volume" != checkout ] || continue
  docker volume rm "$volume" && docker volume create "$volume" &&
    docker run --rm --network none -v "$volume:/to" -v /srv/robin-cold:/from:ro alpine:3.23 \
      tar --numeric-owner -xpf "/from/$volume.tar" -C /to || echo "FAILED: $volume"
done
cd /opt/robin/.suite
docker compose up -d
```

Compose warns that it did not create these volumes, and uses them. Keep
`/opt/robin-upgraded` until the old release works: it has the mail received since.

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
  not rename a node while it holds queued mail. For a new installation, setting
  only `ROBIN_NODE_ID` in each node's environment does both, as long as the
  base `queue.json5` and each `config.json5` leave `nodeId` and `serverId`
  empty, as the suite's do; the steps below are for an installation whose first
  node already runs as `robin1`, without `ROBIN_NODE_ID`.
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

## Scanner replicas

The `scanner-replicas` profile adds a second Rspamd and a second ClamAV,
`suite-rspamd-2` and `suite-clamav-2`. Each answers to the same role alias as
the first, so `spam-backend` and `antivirus-backend` resolve to both and Robin
spreads scans across them (see the `host` setting in [Rspamd](../features/rspamd.md)
and [ClamAV](../features/clamav.md)). While one is stopped, every scan goes to
the other. When one stops answering, the scans already waiting on it fail at
Robin's scan deadline and their mail is deferred; Robin then tries that one
last for a minute.

Start them with the profile, or set `COMPOSE_PROFILES=scanner-replicas` in
`.suite/.env`:

```bash
docker compose --profile scanner-replicas up -d
```

With the production overlay, each replica takes the image, limits, settings and
secrets of the first. Add a 4 GiB ClamAV and a 1 GiB Rspamd ceiling to the
[resource baseline](#single-host-resource-baseline).

- `suite-clamav-2` shares the `suite-clamav-data` volume and runs clamd alone,
  so the suite still downloads signatures once. Only `suite-clamav` runs
  FreshClam, and the replica starts once `suite-clamav` is healthy. FreshClam
  tells `suite-clamav` to reload at once; the replica finds the new signatures
  at its next self-check, within 10 minutes.
- `suite-rspamd-2` reads the same `local.d` and Redis, so it scans with the same
  settings, statistics and history. Its `suite-rspamd-2-data` volume holds only
  its own caches. Robin Admin 1.8.0 and later reload both containers after a
  settings change. With an older `ROBIN_ADMIN_VERSION`, Admin reloads only
  `suite-rspamd`; reload the replica too:

  ```bash
  docker exec suite-rspamd-2 rspamadm control reload
  ```

- Both replicas run on the suite's host: they keep mail scanned while a daemon
  crashes, hangs or restarts for an update, not while the host is down. After
  an image update, recreate one container at a time, for example
  `docker compose up -d suite-clamav`, then `suite-clamav-2` once
  `suite-clamav` is healthy again.

## Moving PostgreSQL, ClamAV and Admin's Rspamd store to named volumes

Installations created before these services used named volumes keep their data
in `store/postgres`, `store/clamav` and `store/rspamd`. The current Compose files
no longer mount those folders, and PostgreSQL initializes a **new empty
database** in an empty volume. Before starting the new release, take a backup,
stop the old services and copy each folder into its volume:

```bash
cd .suite
docker compose stop suite-postgres suite-clamav suite-admin
docker compose up --no-start --no-deps suite-postgres suite-clamav suite-admin
docker run --rm -v "$PWD/../store/postgres:/from:ro" -v suite-postgres-data:/to alpine:3.23 \
  sh -ec 'cp -a /from/. /to/; chown -R 999:999 /to'
docker run --rm -v "$PWD/../store/clamav:/from:ro" -v suite-clamav-data:/to alpine:3.23 \
  sh -ec 'cp -a /from/. /to/; chown -R 100:101 /to'
docker run --rm -v "$PWD/../store/rspamd:/from:ro" -v suite-rspamd-store:/to alpine:3.23 \
  sh -ec 'cp -a /from/. /to/; chown -R 1000:1000 /to'
docker compose up -d
```

Verify the databases and mail flow before deleting the old folders.

## Private scanner and mailbox networks

Rspamd, ClamAV, their replicas and Redis join only the `suite-scan` network,
shared with Robin and Robin Admin's server; Cyrus joins only `suite-mailbox`,
shared with Robin and the IMAP proxy. The normal `up -d` creates both networks and recreates the
affected containers; no data moves. Before upgrading, check what else is
attached to `suite` (`docker network inspect suite`). A separately deployed
module that uses `antivirus-backend`, `spam-backend` or `redis-backend` must
join `suite-scan` explicitly as an external network, and any tool that connects
to Cyrus directly must join `suite-mailbox`; otherwise it loses access. Robin
Admin's server joins `suite-scan` through `docker-compose.override.yaml`, so
keep that file in the deployment's Compose file list.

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
| Robin | 1.5 GiB | 2 | 768 |
| Roundcube | 512 MiB | 1 | 128 |
| Dovecot or Cyrus | 1 GiB | 2 | 384 |
| Cyrus IMAP proxy, when selected | 128 MiB | 1 | 64 |

Core memory ceilings total 9.5 GiB with Dovecot, or 9.625 GiB with Cyrus.
Add the selected Admin/observability/modules' reviewed limits, host memory,
filesystem cache and operating margin. A dedicated 16 GiB host is a planning
starting point for this baseline, not a supported capacity guarantee; do not
launch the full profile into an 8 GiB Docker VM. CPU ceilings may be
oversubscribed and do not imply that much sustained CPU is available. Override
limits in a reviewed final Compose file when workload measurements justify it,
and verify actual container limits with [preflight](#production-preflight).

ClamAV's 4 GiB allowance accounts for database reload headroom. Robin's heap
is 60% of its container limit (about 920 MiB of 1.5 GiB), leaving the rest for
native/thread memory and the small JVM its health check starts every 30
seconds. Set explicit `-Xms`/`-Xmx` in `JAVA_TOOL_OPTIONS` to override it; an
image run without a memory limit sizes the heap from host memory instead.
PostgreSQL has 128 MiB shared memory and a two-minute shutdown grace period. Container limits
do not configure PostgreSQL buffers/pools, Redis maxmemory/eviction/persistence
or scanner queues: those still require data- and workload-specific policy.

Production PostgreSQL accepts 200 connections and keeps 40 of them
(`reserved_connections`) for `robin_mta` and `robin_mailbox`, whose pools need
32. `.suite/db-init/04-connection-limits.sql` caps `robin_roundcube` at 40
connections, `robin_admin` at 60 (its pools need 45) and `robin_monitor` at
10, so a webmail login flood fails webmail requests instead of Robin's
authentication and queue claims. Transactions left idle for five minutes are
ended. New databases apply the caps at initialization; an existing database
needs them applied once, which is safe to repeat:

```bash
docker compose exec -T suite-postgres \
  psql -v ON_ERROR_STOP=1 -U postgres -d robin < db-init/04-connection-limits.sql
```

Raise a role's cap with `ALTER ROLE ... CONNECTION LIMIT` when measurements
justify it, keeping the capped total below the unreserved slots. The
[standby](#postgresql-standby-and-point-in-time-recovery) runs with the same
connection settings: a hot standby that allows fewer connections than its
primary stops replaying WAL, so raise both together. Compose restarts the
standby of the same host with the primary; restart one on
[another host](#a-standby-on-another-host) yourself, before the primary when
raising the limit.

Dovecot explicitly retains one isolated login process per connection, with
100 IMAP login processes and 100 IMAP workers. TLS proxies remain alive after
authentication; `client_limit=500` does not multiply the connection ceiling in
this mode. ManageSieve has 20 login and 20 worker processes. Cyrus allows up to
200 IMAP, 16 Sieve and 16 LMTP children. One account may hold at most 20
Dovecot IMAP connections from one address, or 30 Cyrus IMAP sessions in total,
so a single client cannot take every IMAP process. Cyrus sees every login from
the IMAP proxy's address and has no per-host cap; the cap per client address
sits in the proxy. Its single nginx worker accepts at most 50 connections from
one public address on port 993 and passes the real address on to Robin's login
check. Loopback and private peers (Roundcube, modules) are not capped. When
Docker's userland proxy forwards connections, for example IPv6 clients of an
IPv4 container, every client appears with a private gateway address and is not
capped either; check the addresses in Robin's proxy login log. Dovecot has no
per-address cap. These are ceilings, not promises that all sessions can be
active at once within the memory budget. SMTP has 100 workers per listener,
one for each connection its 100-connection setting allows, and Robin's process
limit leaves room for the workers of all three listeners. Size intake,
scan/auth latency, SQL pools and delivery together.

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
with the rest of the recovery unit. Production Redis starts as root only to copy
its configuration and owner-only secret files into a private runtime directory,
then runs as the image's `redis` user. Its first start after upgrading gives
files in the data volume written by earlier root-run releases to that user. Runtime `CONFIG SET` changes are not a persistent override of the reviewed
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

FreshClam checks hourly. `suite-clamav` also updates the signatures at each
start, before clamd loads them, for up to two minutes; when that fails it
starts on the signatures it has. Health requires the running daemon to report loaded
signature metadata no older than 48 hours, rejects missing/invalid/future
timestamps, and assumes the image's UTC clock. An unhealthy result raises an
operational condition; it does not automatically restart the container or
itself block every scan. Robin waits only for ClamAV to start, not for this
check, so stale signatures never stop Robin from starting or restarting.
Monitor that condition and stop intake if signatures cannot be refreshed
within policy. Clamd and FreshClam file logs rotate at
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
Avoid symlinks into unmounted ACME archive directories. Check the renewed chain
and its key before they go live, write the key as PKCS8, and replace each file
whole: write it beside the old one, then rename it. Keep the previous files for
rollback.

The services take the replaced files in different ways:

- **Robin** checks them every minute and loads a changed pair without a
  restart. A pair that fails its checks, such as a certificate whose key is not
  replaced yet or one that has expired, is logged and the current pair kept.
- **The Cyrus proxy** reads them when nginx starts or reloads. `nginx -t`
  followed by `nginx -s reload` inside `suite-imap-proxy` serves the new pair
  without restarting Cyrus. `nginx -t` checks that the key matches, not the
  dates: an expired chain passes it.
- **Dovecot** reads them when it starts: restart `suite-dovecot`.

Robin does not start with an expired certificate. One that expires while Robin
runs stays in use, but from the next restart Robin exits, and Docker starts it
again, until a valid pair is in place; no SMTP port answers meanwhile. Renew
well before the expiry date.

A script like this one makes a renewal unattended. Save it on the host, for
example as `/etc/robin/renew-mail-tls.sh`, with your hostname and directory:

```sh
#!/bin/sh
# Usage: renew-mail-tls.sh DIRECTORY, which holds the renewed fullchain.pem and privkey.pem.
set -eu
new=$1
name=mail.example.com
live=/etc/robin/mail-tls

# Refuse a certificate for another name, one that expires within a week, or a key that is not its own.
openssl x509 -in "$new/fullchain.pem" -noout -checkhost "$name" | grep -q "does match"
openssl x509 -in "$new/fullchain.pem" -noout -checkend 604800 >/dev/null
[ "$(openssl x509 -in "$new/fullchain.pem" -pubkey -noout | openssl pkey -pubin -outform DER | openssl dgst -sha256)" = \
  "$(openssl pkey -in "$new/privkey.pem" -pubout -outform DER | openssl dgst -sha256)" ]

# Keep the previous pair, then put each new file in place whole. The key is written as PKCS8.
umask 077
install -d -m 0700 "$live.previous"
cp -p "$live/fullchain.pem" "$live/privkey.pem" "$live.previous/"
install -m 0644 "$new/fullchain.pem" "$live/.fullchain.pem"
openssl pkey -in "$new/privkey.pem" -out "$live/.privkey.pem"
mv "$live/.fullchain.pem" "$live/fullchain.pem"
mv "$live/.privkey.pem" "$live/privkey.pem"

# Robin loads the pair within a minute. The Cyrus proxy has to be told; with Dovecot, restart suite-dovecot instead.
docker exec suite-imap-proxy nginx -t
docker exec suite-imap-proxy nginx -s reload

# Fail, so that the ACME client reports it, unless SMTP and IMAPS serve the new certificate.
sleep 90
served() { openssl s_client -connect "127.0.0.1:$1" $2 -servername "$name" </dev/null 2>/dev/null | openssl x509 -noout -fingerprint -sha256; }
want=$(openssl x509 -in "$live/fullchain.pem" -noout -fingerprint -sha256)
[ "$(served 25 '-starttls smtp')" = "$want" ]
[ "$(served 993 '')" = "$want" ]
```

Have the ACME client run it after each renewal, for example
`certbot renew --deploy-hook '/etc/robin/renew-mail-tls.sh "$RENEWED_LINEAGE"'`,
and alert when the client reports a failure. The pair it replaced stays in
`/etc/robin/mail-tls.previous`. To go back while that pair is still valid, copy
it to another directory and run the script with that directory.

Both production mailbox backends mount the complete TLS directory. Existing
Cyrus proxies must be recreated once to adopt that mount instead of the former
individual file binds.

When a company's own CA changes, webmail must trust the new CA before the mail
certificate comes from it. Webmail reads `MAIL_TLS_CA_FILE` as it was when its
container was created, so recreate it after every change to that file:

1. Put the old and the new CA certificate in `MAIL_TLS_CA_FILE`, then run
   `docker compose up -d --force-recreate --no-deps suite-roundcube`.
2. Renew the mail certificate from the new CA as above.
3. Leave only the new CA certificate in the file and recreate webmail again.

Mail clients need the new CA too.

Validate the served chain and hostname from outside on SMTP STARTTLS, SMTPS and
IMAPS after the first renewal. For a warning before expiry, add monitoring
checks in Robin Admin for SMTP on 25 with STARTTLS, 465 and 587 and for IMAP
on 993, each with its certificate warning days; every probe verifies the chain,
the hostname and the dates.
Webmail/Admin HTTPS certificates and the suite gateway's internal CA are separate
identities. Update trusted proxy CA files intentionally, never disable upstream
verification to hide a renewal problem.

## Monitoring and remaining acceptance

Set `POSTMASTER_ADDRESS` to a monitored mailbox or alias before starting the
production Dovecot backend. The entrypoint accepts an unquoted ASCII mailbox
address; provision its destination through the normal account/alias workflow.
The demo-only default is `postmaster@localhost`. Production Compose requires an
explicit value, and [preflight](#production-preflight) rejects the localhost default or a running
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
Installations with an earlier copy of the policy should install it again: it now
covers Roundcube's `apache2` folder and the PostgreSQL standby's log.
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
agent/installer have Docker-socket privilege. Robin still runs as root because
its existing store, log and configuration-cache files are root-owned; production
drops every capability except binding the mail ports (`NET_BIND_SERVICE`) and
reading operator-owned secret/TLS files (`DAC_OVERRIDE`). Running it as a
non-root user needs a reviewed ownership migration of those files first. Production management APIs require
the shared Basic credential, except minimal liveness, and can expose effective secrets. Their private HTTP
transport still requires network isolation. Treat network
membership, host access and reverse-proxy configuration as privileged.

Production acceptance remains a separate phase: fresh-host restore drill with
mail, TLS renewal, inbound/submission/relay-boundary checks, durable queue outage
recovery, and deployment-specific MX/PTR/SPF/DKIM/DMARC/signing provisioning.

## Production preflight

`.suite/preflight.py` checks an installed production deployment before mail is
opened to it, and again after each change: the configuration in the database
and the one Robin loaded, the first mail domain, and for every service its
reviewed image, hard limits, health and published ports. It only reads, and it
accepts local state alone: DNS, reputation, firewall and delivery need their
own checks. Collect what it reads first. The rendered Compose model holds
secrets, so keep it where only you can read it, and set `ROBIN_API_AUTH` in
your shell to its value in `.suite/.env`:

```bash
cd .suite
(umask 077; mkdir -p ~/preflight)
docker compose config --format json > ~/preflight/compose.json
docker inspect $(docker ps -aq) > ~/preflight/containers.json
curl -sS -u "$ROBIN_API_AUTH" -o ~/preflight/runtime-status.json \
  "http://$(docker inspect --format '{{(index .NetworkSettings.Networks "suite").IPAddress}}' suite-robin):8080/config/status"
python3 preflight.py --compose-json ~/preflight/compose.json --postgres-container suite-postgres \
  --runtime-status ~/preflight/runtime-status.json --image-lock ~/preflight/image-lock.json \
  --containers-json ~/preflight/containers.json
```

It prints `"status": "local-state-accepted"` and exits 0 when the host passes;
otherwise it lists what blocks it and exits 1. A new installation is blocked
with `No enabled managed domains` until its first domain is enabled in Admin.
When it cannot read what it was given, such as a status that Robin refused for
a wrong credential, it names only the kind of error and exits 2.

The image lock, `image-lock.json`, is a file you write once you have reviewed
the images this host runs, with an entry for every service but
`suite-config-init`. List the services with their image references and the IDs
of those images on this host:

```bash
docker inspect --format '{{index .Config.Labels "com.docker.compose.service"}} {{.Config.Image}} {{.Image}}' $(docker ps -aq)
```

```json
{
  "images": {
    "suite-postgres": {
      "reference": "postgres@sha256:<64 hexadecimal digits>",
      "id": "sha256:<64 hexadecimal digits>",
      "version": "18.1"
    },
    "suite-robin": {
      "reference": "robin-suite:<reviewed-commit>",
      "id": "sha256:<64 hexadecimal digits>",
      "sourceRevision": "<the 40 digits of: git rev-parse HEAD>"
    }
  }
}
```

- `reference` and `id` are as listed. An image built on a host has another ID
  on every host, so each host has its own lock.
- `sourceRevision` is for a reference without `@sha256:`, and is the commit you
  reviewed: the suite checkout's for the images built from it, and the Robin
  Admin release's for the images of Admin's services, which
  `git ls-remote https://github.com/transilvlad/robin-admin.git 'refs/tags/v<ROBIN_ADMIN_VERSION>^{}'`
  gives.
- `version` is for `suite-postgres`, as `postgres --version` in its container
  reports it, and for `suite-dovecot` its Dovecot version: preflight takes
  PostgreSQL 18 and Dovecot 2.4.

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
