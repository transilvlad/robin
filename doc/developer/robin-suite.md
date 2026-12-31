# Robin Full Suite

Complete email infrastructure suite bundling Robin MTA with Dovecot or Cyrus IMAP, PostgreSQL, Redis, ClamAV, Rspamd, Roundcube, and Robin Admin.

## Purpose

This suite has a **demo-friendly default** and an explicit production overlay.
Development uses `cfg/`, performance workloads use `.perf/`, and fault-injection
tests use the isolated `.integration/` stack.

Production hardening is still in progress: deployment-specific production
acceptance remains to be completed. Recovery tooling, operator procedures and
[Compose/Ansible examples](../../examples/docker-compose/README.md) are provided;
see [Suite operations](suite-operations.md) before upgrades or restores. The
default compose path includes demo TLS material and three sample mailboxes with
published passwords (see [Mailbox Provisioning](#mailbox-provisioning)) so a
local suite can start; production deployments must include
`docker-compose.production.yaml`, provide operator-issued TLS material, and
provision their own users. Robin Admin is bound to
`127.0.0.1` by default; keep it there or put a trusted reverse proxy/firewall
in front before exposing it. The co-located Robin Admin agent runs as root and
mounts the Docker socket, which grants host-level control. Robin Admin's module
installer also mounts the Docker socket; it is disabled by default and should
only be enabled on a trusted host.

## Host requirements

- **Docker Compose 2.38.2 or later**, version 5 included. Older ones refuse the
  suite's Compose files with messages such as `conflicts with imported resource`,
  or lack the option `recovery.py` needs. `docker compose version` shows yours.
  Docker's own packages have a current one (`docker-compose-plugin`, see
  [Docker's instructions](https://docs.docker.com/compose/install/linux/)), as does
  `docker-compose-v2` in the updates of Ubuntu 22.04 and 24.04. Debian 13's
  `docker-compose` is too old.
- **Docker Engine run by root, without user-namespace remapping.** Rootless Docker
  and the daemon's `userns-remap` are not supported: they give the containers other
  user numbers than the host's, so the services could not read their secret files or
  write to their folders. Docker Desktop is fine for a local suite.

## Quick Start

In this guide, run every `docker compose` command for the suite in the `.suite`
folder, and everything else from the checkout root. Compose looks up the files
that `COMPOSE_FILE` names in `.suite/.env` in the folder a command is run from,
whatever `--project-directory` says.

```bash
# Local/demo deployment: configure independent Admin/module secrets
cp .suite/.env.example .suite/.env
# Edit every required .env value; use openssl rand -hex 32 for each secret
# Optionally set MAILBOX_BACKEND=cyrus (default: dovecot)
# Both need root on Linux, to give files to the containers' users; not sudo on Docker Desktop
sudo bash .suite/init-secrets.sh
# Prepare log/data directories and their owners
sudo bash .suite/init-suite.sh --demo

# Start the complete suite
cd .suite
docker compose up -d --build

# Verify all services are healthy
docker compose ps

# Access webmail
open http://localhost:8888

# Access Robin Admin
open https://localhost:3443
```

For a fresh production installation, follow the
[production Compose guide](../../examples/docker-compose/README.md), including
reviewed images, independent API credentials and operator-issued TLS. Use
`init-suite.sh --production`, not the demo initializer. Initialization refuses an
existing `suite-postgres-data` volume; it is not an existing-demo migration.

### Mailbox backend

Mailboxes are stored in Dovecot by default. Set `MAILBOX_BACKEND=cyrus` in
`.suite/.env` before the first start to use Cyrus IMAP instead. Users, aliases
and auto aliases work the same way with both. See
[Suite mailbox backends](suite-mailbox-backends.md) for the differences and
for switching an existing installation.

The Robin Admin installer is optional. On a trusted host, enable it explicitly:

```bash
docker compose --profile installer up -d
```

### Credentials and database roles

`DB_PASSWORD` in `.suite/.env` belongs only to `robin_admin`.
`MONITOR_DB_PASSWORD` belongs to `robin_monitor` (a `pg_monitor` member, not a
database administrator). These values must be independent high-entropy hex
secrets. Application and maintenance passwords are ignored files created by
`init-secrets.sh`, mounted only into services that need them:

| Role | Credential source | Access |
|------|-------------------|--------|
| `postgres` | `secrets/postgres_password` | Bootstrap/maintenance superuser; not supplied to applications |
| `robin_mta` | `secrets/mta_db_password` | Owns queue/config tables; reads mailbox directory |
| `robin_mailbox` | `secrets/mailbox_db_password` | SELECT on users and alias tables only |
| `robin_roundcube` | `secrets/roundcube_db_password` | Owns only the separate Roundcube database |
| `robin_admin` | `.env` `DB_PASSWORD` | Owns Admin tables; manages mailboxes, queue and configuration |
| `robin_monitor` | `.env` `MONITOR_DB_PASSWORD` | PostgreSQL monitoring; administrative operations may be denied |

`secrets/robin_admin_dkim_api_key` is not a database credential: it is the API
key Robin presents to Robin Admin for DKIM signing keys. Likewise
`secrets/robin_admin_ingest_api_key` is the API key Robin's bots post reports to
Robin Admin with.

Compose mounts each file with the owner and mode it has on the host. On Linux,
`init-secrets.sh` therefore runs as root and lets each file be read only by the
user that reads it in a container; the folder itself is closed to other host
accounts (mode 0700).

| Files | Read by | Mode |
|-------|---------|------|
| `rspamd_controller.inc`, `rspamd_redis.inc` | Rspamd, group 11333 | 0640 |
| `roundcube_des_key` | Roundcube's web server, group 33 | 0640 |
| `robin_admin_dkim_api_key`, `robin_admin_ingest_api_key` | Robin Admin, group 1000, and Robin as root | 0640 |
| `rspamd_controller_password`, `rspamd_enable_password` | Robin Admin, group 1000 | 0640 |
| Every other file | The container's root user, before it drops its rights | 0600 |

Run without root on Linux, the script still creates the files, then stops and
names those it could not hand over: rerun it with `sudo`, which changes no value.
Rerun it too after an image changes the user its service runs as. Docker Desktop
on Windows and macOS keeps no Linux owners and needs none of this.

On its first start PostgreSQL checks these files, `DB_PASSWORD` and
`MONITOR_DB_PASSWORD` before it creates a database: correct what its log names and
start it again.

#### If PostgreSQL's first start fails

If the first start stops later, for example because a script in `db-init/` fails,
the database exists without all of the suite's roles and tables. PostgreSQL then
refuses to start on it, with `the first start, which created it, stopped before the
suite's roles and tables were complete`. Nothing is removed. It refuses only the
data directory that first start created: not a database of another major version, a
restored backup or a promoted standby.

1. Find and correct the cause, the first error in
   `docker compose logs suite-postgres` or `log/postgres`.
2. Check whether the directory holds data. This starts PostgreSQL on it for a
   moment, out of reach of the network, and lists the number of rows in every table;
   it changes none:

   ```bash
   docker compose stop suite-postgres
   docker compose run --rm --no-deps suite-postgres check-data
   ```

   After a failed first start there are no rows but those of the `db-init/` scripts:
   none in production, and in the demo three in `users` and one each in `aliases`
   and `auto_aliases`.
3. **Only if that is all there is**, remove the container and its volume, and start
   again. `suite-postgres-data` is the default; use yours if you set
   `POSTGRES_DATA_VOLUME`:

   ```bash
   docker compose rm -sf suite-postgres
   docker volume rm suite-postgres-data
   docker compose up -d
   ```

   If there is other data, or the check says that its listing is incomplete, keep
   the volume. Copy it first, then remove only the mark, and PostgreSQL starts on
   the directory as it is:

   ```bash
   docker compose run --rm --no-deps --entrypoint rm suite-postgres /var/lib/postgresql/suite-init-unfinished
   docker compose up -d
   ```

   Then compare its roles and tables with `db-init/`, which does not run again.

To [restore a pgBackRest backup](suite-operations.md#restoring-to-a-point-in-time)
into that volume instead, run the check of step 2 first, which also shuts the
database down properly, then restore with `--delta`: PostgreSQL starts on a restored
directory without further steps.

Robin and Admin still create/migrate their own tables, so they have CREATE on
the `public` schema; neither has superuser, role-creation, or database-creation
rights. Separating migrations from runtime credentials is future hardening.
The Admin role cannot read the PostgreSQL owner password. Docker socket access
remains an independent privileged path and must be controlled.

Robin resolves `{$secret:MTA_DB_PASSWORD}` and `{$secret:MAILBOX_DB_PASSWORD}`
from its file-backed secret environment settings. Dovecot's startup wrapper reads
the same mailbox credential file and explicitly imports it into its auth workers;
Cyrus does not read the database and checks passwords through Robin instead. Its
`cyrus` admin password is `secrets/cyrus_admin_password`.
Roundcube's image reads its named Docker secret. `secrets/roundcube_des_key` is
a separate 24-character session encryption key, also generated by the script;
retain it across restarts and include it in protected backups.
See [External secrets](../features/secrets.md).

Admin requires `ROBIN_API_AUTH=username:password`, shared by Robin, Admin and
production Cyrus callbacks. Use a unique random password, not a mailbox or
database credential. Both private HTTP endpoints use Basic authentication;
keep their network isolated because Basic does not encrypt credentials.
The default demo endpoints remain unauthenticated, but Admin still requires this
setting to issue management requests.
The pinned public Admin release is 1.9.1 (`ROBIN_ADMIN_VERSION` in
`.suite/.env.example`). It authenticates management reload/status requests, which
releases before 1.2.0 do not. Set `SUITE_LOG_MOUNT`
to this checkout's absolute `log` directory for the co-located agent.
The production Cyrus backend passes the same credential to both the IMAP proxy
and Cyrus's PAM callback. Rebuild the reviewed Cyrus image from this checkout
when upgrading these scripts; both legacy and JMAP entrypoints prepare a private
runtime header file before accepting logins.

### PostgreSQL standby and backups

Add `.suite/docker-compose.postgres-replica.yaml` after the normal suite files
for continuous WAL archiving with pgBackRest and a streaming standby of
PostgreSQL. [PostgreSQL standby and point-in-time recovery](suite-operations.md#postgresql-standby-and-point-in-time-recovery)
covers enabling it, backups, failover and restoring to a point in time.
`docker-compose.postgres-s3.yaml` adds an encrypted copy of the backups in
S3-compatible storage, self-hosted such as MinIO, Garage or Ceph, or a cloud's,
and `docker-compose.postgres-remote-standby.yaml` runs the standby on another
host. With these overlays, the `postgres` superuser logs in only through the
container's socket, and other hosts must use TLS where it is enabled.

### A copy of mail in S3

`.suite/docker-compose.s3.yaml` runs Garage, a self-hosted S3 compatible store,
so that Robin can keep a copy of every received message as an object. It is
optional and stores nothing until `s3.json5` enables it.
[Keeping a copy of mail in S3](suite-operations.md#keeping-a-copy-of-mail-in-s3)
covers enabling it, reading the copies and using a store elsewhere.

### Spam and ham reporting addresses

`cfg/bots.json5` ships two reporting addresses, `reportSpam@example.com` and
`reportHam@example.com`; change the domain to yours. A user who signed in to
send mail attaches a message to a new one and sends it to the first to report
spam, or to the second to report mail wrongly marked as spam. Robin passes each
attached message to Robin Admin, which keeps it with who reported it, has
Rspamd learn it and lists it under **Rspamd -> Training**, where a wrong report
can be relabelled or removed. Mail sent to these addresses without signing in is
not treated as a report.

The demo profile sets this up itself. The reporting addresses, and the DMARC, TLSRPT
and forensic ones, sign in to Robin Admin with the API key in
`secrets/robin_admin_ingest_api_key`, which `init-secrets.sh` generates and
Robin Admin accepts from its first start; the key can post reports and read
nothing. Robin Admin registers the suite's Rspamd with its training folder and
controller passwords (see
[Scanner credentials and DKIM](#scanner-credentials-and-dkim)). The production
profile ships no bot addresses: Robin Admin is set up the same way there, and
the operator adds the bots to `bots.json5` with the same `authType` and
`authValue` as `.suite/cfg/bots.json5`. This needs a Robin Admin release with
the reporting endpoints, later than 1.9.1. An existing installation follows the
[upgrade note](suite-operations.md#upgrade-and-rollback). [Bots](../features/bots.md#spam-and-ham-reporting-bots)
describes the options.

### PostgreSQL TLS

Add `.suite/docker-compose.postgres-tls.yaml` after the normal suite files to
enable verified PostgreSQL connections for modules such as Robin CLens. It works
with both the local/demo suite and the production overlay. Set
`POSTGRES_TLS_CERT_FILE` and `POSTGRES_TLS_KEY_FILE` to absolute paths for an
operator-issued certificate chain and its unencrypted private key. The server
certificate must include `DNS:postgres-backend` in its subject alternative names.
Keep the key outside the checkout in a directory restricted to trusted operators.

For production, retain the following file list in `.suite/.env` so start, backup
and recovery commands resolve the same model:

```dotenv
COMPOSE_FILE=docker-compose.yaml:docker-compose.override.yaml:docker-compose.production.yaml:docker-compose.postgres-tls.yaml
POSTGRES_TLS_CERT_FILE=/etc/robin/postgres/server.crt
POSTGRES_TLS_KEY_FILE=/etc/robin/postgres/server.key
```

For local development, omit `docker-compose.production.yaml` from that list. A
separate local CA may issue the certificate, but production must not reuse test
keys. Inspect the model with:

```sh
docker compose config --quiet
```

During a planned database maintenance window, apply it with:

```sh
docker compose up -d --no-deps --force-recreate suite-postgres
```

The entrypoint copies the mounted file secrets into a private tmpfs directory,
sets the key owner to `postgres` with mode 0600, and enables TLS 1.2 or newer.
Missing, empty or invalid material prevents startup. No database reinitialization
or image rebuild is required to enable TLS, and the existing data volume remains
in place. Recreating PostgreSQL interrupts current database connections, so check
dependent services before resuming mail flow.

Give clients only the issuing CA. For CLens, set `CLENS_POSTGRES_CA_FILE` to that
CA and retain `CLENS_POSTGRES_SSLMODE=verify-full` with host `postgres-backend`.
Validate the connection from the client's private network, including rejection
of an unrelated CA and a hostname absent from the certificate. PostgreSQL's
ordinary readiness check does not establish client certificate verification.
On its own, the overlay does not change `pg_hba.conf` or require TLS from
existing clients; non-TLS clients remain compatible, and PostgreSQL stays
unpublished on the private suite network. With the
[standby overlays](#postgresql-standby-and-backups), PostgreSQL writes its own
client authentication at every start: clients on other hosts must use TLS,
while the suite's own containers need not, and
`docker-compose.postgres-remote-standby.yaml` publishes PostgreSQL on
`POSTGRES_PUBLISH_ADDRESS` for a standby on another host.

For certificate renewal, replace the operator-owned files and recreate only
`suite-postgres` with the same Compose model. File replacement requires recreation
to remount the secrets and refresh the tmpfs copies. When rotating the issuing
CA, distribute the new client trust before switching the server certificate.
Back up the certificate paths and private material with the deployment secrets.

### Scanner credentials and DKIM

`init-secrets.sh` generates independent controller/read and controller/enable
passwords, plus one Redis password shared by Redis and Rspamd. Ignored derived
files `rspamd_controller.inc`, `rspamd_redis.inc`, `redis_auth.conf` and
`redis_auth.acl` supply
these settings; production Redis requires authentication and its healthcheck
uses the same credential. Set `REDIS_ADMIN_DSN` in `.suite/.env` to
`redis://:<contents of secrets/redis_password>@redis-backend:6379` for Admin's
direct Redis client. Robin Admin registers the suite's Rspamd at start, with
its store and training folders and the controller and enable passwords, which
it reads from the two password files mounted read-only into it and keeps
encrypted; nothing is typed in. A folder set in Admin is kept, and the files
stay the passwords: after a rotation, recreate Robin Admin as well.
Rspamd takes the same passwords in both profiles: production includes
`rspamd_controller.inc` from its `local.d`, and the demo mounts it as
`override.d/worker-controller.inc`, where it stands over a controller password
saved to `local.d` from Admin.
Redis and scanner ports remain private.
The external Redis ACL file owns the default user's administrative credential,
so `CONFIG REWRITE` cannot persist an old password over a later rotation.
Existing inline Redis `user` rules or a custom ACL policy require explicit
migration/review; do not combine them with this generated ACL file.

The script preserves existing passwords and refuses empty/invalid scanner
credentials or derived files that no longer match their source passwords.
Scanner passwords are 64 hexadecimal characters, with LF line endings.
For intentional Redis rotation, stop mail ingress during planned maintenance,
replace `secrets/redis_password`, remove only `rspamd_redis.inc` and
`redis_auth.acl`, then rerun the script and recreate **both** Redis and Rspamd
using the production Compose model. Retain the Redis data volume, update
`REDIS_ADMIN_DSN` and recreate Admin too. For controller
rotation, replace the relevant password file, remove only
`rspamd_controller.inc`, rerun the script and recreate Rspamd and Robin Admin,
which reads the new password at start. Update other controller clients too. Docker secret/bind replacements are not a live reload mechanism.
Keep secret files and backups restricted to trusted operators.

In the demo profile, Robin signs outbound mail itself with the DKIM keys Robin
Admin keeps (`dkimSigning.keySource: "robin-admin"` in `.suite/cfg/rspamd.json5`).
It asks Admin at `http://admin-backend:3001/api/dkim/signing-key` with the API
key in `secrets/robin_admin_dkim_api_key`, which `init-secrets.sh` generates and
the suite mounts into Robin and Robin Admin as
`/run/secrets/robin_admin_dkim_api_key`. No key
file is written for Robin. A domain without an active key in Admin is sent
unsigned. While Admin does not answer, Robin uses its last answer for the
domain, up to a day old, and refuses only the mail of domains it has none for
with a temporary failure, so senders retry it; a key Admin refuses sends it unsigned and logs an
ERROR. Robin Admin has this API since 1.8.0; an
older one answers 404, and mail is sent unsigned. See
[keys from Robin Admin](../features/rspamd.md#keys-from-robin-admin). To rotate
the API key, replace the file, then recreate `suite-robin` and Admin's backend.
Robin refuses to start with signing enabled and the file missing or empty.

**In production, Rspamd signs, with a key you put in place by hand.** The
production profile keeps Rspamd as the only signer: its `rspamd.json5` has
the same Robin Admin settings with Robin's own signing off, and its
`dkim_signing.conf` names one key file per domain, with the selector `default`.
Robin Admin's **DKIM Keys** page does not drive that signing as shipped: a key
generated, imported or promoted there has its own dated selector, and neither
replaces the file below nor changes the selector Rspamd signs with. Do not take a
key's state on that page as proof that production mail is signed with it. To
manage production keys in Admin instead, change the signer first: let Admin manage
`dkim_signing.conf`, or turn on Robin's own signing and Rspamd's off, as
[Robin Admin's DKIM guide](https://github.com/transilvlad/robin-admin/blob/v1.9.1/doc/dkim-keys.md#where-keys-live)
describes, and check a sent message's `DKIM-Signature` before relying on it.
Provision a domain-specific DKIM private key at
`.suite/etc/rspamd/production/local.d/dkim/<domain>.default.key` and publish its
public key at `default._domainkey.<domain>`. The key directory is ignored by Git;
restrict access while allowing Rspamd's worker UID to read the keys
(`sudo chown root:11333` and `chmod 640` on each file).
Production signing uses the authenticated task and header From domain, not
client-supplied signing headers; Robin's sender grants remain the authorization
boundary. Inbound mail is not signed. A missing key produces **no signature**,
so the production `rspamd.json5` requires fresh signing output and temporarily
refuses authenticated outbound mail when signing is unavailable. The demo
profile does not require signatures. Verify actual signatures before routing
production mail, and monitor signing failures. After replacing a key, restart Rspamd to clear its
key cache; retain the old DNS selector through the delivery/verification window,
or configure a new selector for a planned rollover.

Greylisting remains disabled as the baseline policy; Robin handles its temporary
action, but enabling it intentionally delays mail. Rspamd's container healthcheck asks the
scanning worker on port 11333 for `/ping`, so stalled or dead workers mark it
unhealthy. It does not prove rule, DNS or Redis health: use authenticated
controller requests and real scans to establish live readiness.

### Configuration ownership

The PostgreSQL configuration store, edited by Robin Admin, is authoritative.
`suite-config-init` copies `.suite/cfg` templates into a writable named-volume
cache only when those files do not exist. Robin synchronizes that cache, not the
checked-in configuration directory. `config.json5` is mounted read-only and
excluded from synchronization; it supplies external bootstrap credentials and
requires synchronization (`required: true`): Robin never starts on the
templates. While PostgreSQL is down, a restarting node can use the cache of its
last successful synchronization, but its queue and SQL authentication still
need the database: it exits and Docker restarts it (`restart: unless-stopped`)
until PostgreSQL answers, within about a minute of its return.

After bootstrap, edit non-secret settings through Admin. Store references, never
credential values, in both base and per-server overrides. Changing a template
does not overwrite an existing cache or database row.
Existing installations must explicitly update authoritative endpoint
authentication settings and any saved Fleet API credentials to match, as part
of the reviewed migration. Replacing templates alone does not secure an
already-initialized installation.

### Production mail policy

Fresh production configuration enables explicit envelope/From/Sender grants,
managed-domain recipient routing and authenticated principal/domain budgets.
Provision an enabled `mail_domains` row and explicit `mail_sender_grants` for
each account before submission. The initial migration creates primary grants
only for users already present when it runs; later provisioning must maintain
those rows too. Receiving aliases do not automatically grant send-as rights.
Robin Admin exposes this as an explicit **Domains & send-as** workflow, not an
automatic part of Users CRUD. An administrator must approve/enable the domain,
create the mailbox and add its matching `primary` grant before opening access.
Editor-level account creation alone does not finish provisioning. Alias-only
domains also need approval; receiving aliases need separate reviewed send-as
grants when sending is intended. Never silently re-enable a disabled domain.
Account rename revokes the old sender grants rather than transferring them:
review routing references and explicitly provision the new identity afterward.
Do not rerun the initial migration as ongoing reconciliation: its backfill can
restore deliberately revoked primary grants.

Explicit aliases take precedence over a mailbox, which takes precedence over
automatic aliases. Managed automatic aliases retain all destinations.
External alias forwarding and per-domain plus addressing/catch-all remain
explicit operator choices; external forwarding is disabled initially.

The starting one-hour account budgets are 200 message attempts, 1,000
recipients, 100 MiB, five concurrent authenticated connections and 20 failed
password attempts. Domain budgets are 2,000 messages, 10,000 recipients,
1 GiB and 50 connections. These are conservative policy defaults, not measured
throughput or a bulk-mail plan. Rejected attempts consume budget; counters are
process-local and reset on process restart. Review the policy with tenants and
see [submission limits](../features/dos-protection.md#authenticated-submission-limits)
before increasing it or adding instances.

Existing deployments must explicitly migrate authoritative **base** rows and
review all per-server overrides for `senderAuthorization`, `recipientRouting`,
`submissionLimits` and required Rspamd signing. Instance overrides cannot
introduce keys missing from their base. Do not initialize, reseed or replace a
live database to adopt these templates. Preflight rejects disabled/missing
policies even when runtime fingerprints match.

### Delivery concurrency

The queue uses eight workers, at most 16 in-flight items and claim batches of 16.
LMTP independently pools at most eight connections, below Dovecot's 16-process
LMTP limit. These are bounded starting points, not benchmark results: monitor
queue age, connection waits, memory and disk latency before increasing them.

### TLS modes

The base suite mounts `.suite/etc/demo-tls/robin-keystore.jks` for Robin and
generates a local IMAP certificate in `.suite/etc/dovecot/certs`, used by
Dovecot or the Cyrus IMAP proxy. This is
only for local/demo use. The production overlay requires `MAIL_TLS_DIR` and
swaps in `cfg-production/server.json5`, which points Robin at
`/run/robin-tls/fullchain.pem` and `/run/robin-tls/privkey.pem`; it also mounts
the same certificate and key into Dovecot or the IMAP proxy. Do not use the bundled demo keystore
for a shared or Internet-facing deployment.

### Existing deployments: migration required

**Do not restart an existing demo deployment with this configuration without
migrating it first.** PostgreSQL init scripts only run for an empty data directory.
New roles, grants, secret mounts, and the named configuration cache do not convert
the existing `robin` superuser installation automatically.

Back up database, mailboxes, queue files, and current configuration. Provision the
new roles and scoped grants with a maintenance account, transfer existing queue
and config table ownership to `robin_mta`, transfer Admin tables to `robin_admin`,
and separate Roundcube ownership. Replace stored literal credentials in all
configuration layers with references and rotate them; provision secret files and
`.env` before switching application credentials in a maintenance window.
Existing sample users are not deleted automatically: explicitly remove or rotate
them after checking for data that must be retained. Never delete the existing
database directory or use `down -v` as a migration procedure.

Run `docker compose` inside `.suite` rather than with
`-f .suite/docker-compose.yaml`: passing `-f` skips `COMPOSE_FILE` and
`docker-compose.override.yaml`, which points Robin Admin's mounts at this suite.
The included Robin Admin Compose files and images share `ROBIN_ADMIN_VERSION`;
update that value in `.suite/.env` when moving to another published version.
The gateway's default host address and port are `127.0.0.1:3443`; if changing
the bind address for a reverse proxy, set `ADMIN_HTTPS_BIND` (for example,
`0.0.0.0`) only when network access is appropriately restricted. The production
overlay applies the same loopback default itself, so an explicit `-f` list that
omits `docker-compose.override.yaml` does not publish Admin on every interface.

## Architecture

```
                        ┌─────────────────┐
                        │   PostgreSQL    │
                        │   (Auth + Queue)│
                        └────────┬────────┘
                                 │
                     ┌───────────┴───────────┐
                     │                       │
                     ▼                       ▼
┌──────────────┐  ┌─────────────────┐  ┌─────────────────┐
│ SMTP Client  │─▶│   Robin MTA     │  │    Dovecot      │
│              │  │  SMTP Server    │  │  IMAP / LMTP    │
└──────────────┘  └────────┬────────┘  └────────▲────────┘
   SMTP:25/465/587          │                    │
                           │                    │ LMTP:24
                ┌──────────┼────────┐           │
                │          │        │           │
                ▼          ▼        ▼           │
         ┌──────────┐ ┌────────┐ ┌──────────────┴─┐
         │  ClamAV  │ │ Rspamd │ │ DovecotStorage │
         │  :3310   │ │ :11333 │ │   Processor    │
         └──────────┘ └────────┘ └────────────────┘
              │            │
              └─────┬──────┘
                    │
                    ▼
           ┌─────────────────┐
           │  Email Accepted │
           │   or Rejected   │
           └─────────────────┘

┌──────────────┐  IMAPS:993   ┌─────────────────┐
│ Email Client │◀─────────────│    Dovecot      │
│              │              │                 │
└──────────────┘              └────────▲────────┘
                                       │
┌──────────────┐  HTTP:8888            │
│   Browser    │─────────────▶┌────────┴───────┐
│              │              │   Roundcube    │
└──────────────┘              └────────────────┘
```

With `MAILBOX_BACKEND=cyrus`, Cyrus IMAP takes Dovecot's place for LMTP and an
nginx mail proxy serves IMAPS, authenticating logins through Robin. See
[Suite mailbox backends](suite-mailbox-backends.md).

## Services

Every service is named `suite-<component>` (container and Compose service) and
is reached by its role alias. Other applications that join the suite, such as
Robin Admin and its modules, use the role aliases on the shared `suite` network.
Services without authentication sit on narrower networks:

| Network | Members | Why |
|---------|---------|-----|
| `suite` | Robin, PostgreSQL, Roundcube, Dovecot or the IMAP proxy, Robin Admin, modules | Shared application network |
| `suite-scan` | Robin, Robin Admin's server, Rspamd, ClamAV, Redis | Rspamd's scanning worker DKIM-signs for any supplied authenticated user and clamd obeys `SHUTDOWN` |
| `suite-mailbox` (Cyrus only) | Robin, the IMAP proxy, Cyrus | Cyrus pre-authorizes every LMTP client and accepts plaintext IMAP logins |

Neither narrower network is `internal`: Rspamd needs DNS, FreshClam downloads
signatures and the IMAP proxy publishes port 993. Docker still keeps traffic
between different bridge networks apart. A module that needs clamd or Redis
must explicitly join `suite-scan`; treat that as granting it the DKIM signer.
With the Dovecot backend, Dovecot stays on `suite` because Roundcube and IMAP
modules reach it directly, so its LMTP listener remains reachable from `suite`
members; Cyrus is the isolated backend.

| Service | Container | Role alias | Host ports | Purpose |
|---------|-----------|------------|------------|---------|
| Robin MTA | `suite-robin` | `mta-backend` | 25, 465, 587 | SMTP reception and authenticated submission |
| Dovecot | `suite-dovecot` | `imap-backend`, `lmtp-backend` | 993 | IMAPS; LMTP stays private (default backend) |
| Cyrus IMAP | `suite-cyrus` | `mailbox-backend`, `lmtp-backend` | none | Mailbox storage and LMTP (`MAILBOX_BACKEND=cyrus`) |
| IMAP proxy | `suite-imap-proxy` | `imap-backend` | 993 | IMAPS for Cyrus; logins checked by Robin (`MAILBOX_BACKEND=cyrus`) |
| PostgreSQL | `suite-postgres` | `postgres-backend` | none | User auth & relay queue |
| Redis | `suite-redis` | `redis-backend` | none | Rspamd statistics, history and module state; Robin's shared limits when several nodes run |
| ClamAV | `suite-clamav` | `antivirus-backend` | none | Virus scanning |
| Rspamd | `suite-rspamd` | `spam-backend` | none | Spam/phishing detection |
| Roundcube | `suite-roundcube` | `webmail-backend` | 127.0.0.1:8888 | Webmail; HTTPS proxy required for remote access |
| Robin Admin | `suite-admin-gateway`, `suite-admin`, `suite-admin-ui`, `suite-admin-agent` | `admin-gateway`, `admin-backend`, `admin-frontend` | 127.0.0.1:3443 | Web UI for the suite |

`MAIL_BIND` defaults to `127.0.0.1`. Set it explicitly to an appropriate public
interface (or `0.0.0.0`) only after reviewing the host firewall and TLS.
PostgreSQL, scanners, LMTP and Robin APIs are not published, except PostgreSQL
on a private address with `docker-compose.postgres-remote-standby.yaml`.
For temporary local diagnostics, explicitly include all three Compose files:

```bash
docker compose -f docker-compose.yaml -f docker-compose.override.yaml \
  -f docker-compose.host.yaml up -d
```

This adds loopback-only PostgreSQL `5434`, Robin APIs `28080`/`28090`, and the
Rspamd controller `11334`. The API examples below require this overlay.
The demo APIs have no application authentication; the production overlay requires
the shared Robin/Admin Basic credential described above. These APIs can expose
resolved secrets and perform administrative actions. Treat membership of the
shared `suite` network as privileged, and of `suite-scan` and `suite-mailbox`
even more so; do not attach untrusted containers or proxy these APIs publicly. Validate authenticated Admin reload against the selected
Admin release before production acceptance.

### Certificates and mail policy

Supply a CA-issued chain with the leaf first in `MAIL_TLS_DIR/fullchain.pem`
and its matching, unencrypted PKCS8 RSA or EC key in `privkey.pem`. Both services
mount the directory read-only. Protect the key with host permissions while
allowing the container processes to read it. The certificate must cover
`MAIL_HOSTNAME`; Roundcube verifies both the chain and that hostname even though
it connects using private backend aliases, and trusts the public CAs its image
carries. For a certificate from a company's own CA, set `MAIL_TLS_CA_FILE` in
`.suite/.env` to that CA's certificate in PEM, readable by every user, and
Roundcube trusts it alone; no change to the image is needed. Mail clients
need the same CA. No demo certificate is generated or
mounted by the production overlay. Demo initialization uses self-signed material.
Robin refuses startup for unreadable or invalid TLS
material, expired PEM certificates, and mismatched PEM keys.

Modules and scanners on the suite's networks, such as Robin CLens and Robin
Sentinel, serve HTTPS under private names that no public CA certifies. Set
`MODULE_TLS_CA_FILE` in `.suite/.env` to the PEM certificate of the CA that
issued their certificates, readable by every user; one file can hold several.
Robin Admin then trusts it as well as the public CAs, and Robin mounts it for a
[scanner stage](../features/external-scanners.md#transport-and-limits) to name as
`caFile: "/run/secrets/module_tls_ca"`. Recreate both services after setting or
replacing it: `docker compose up -d --force-recreate suite-robin suite-admin`.

Issuance and renewal are operator responsibilities for now. Replace both files
in the mounted directory: Robin loads the changed pair within a minute, and the
IMAP proxy is reloaded or Dovecot restarted, as
[Certificate renewal](suite-operations.md#certificate-renewal) describes.
Do not leave an expired chain in place: Robin does not start with one.
Outbound TLS uses the JVM's CA trust roots (`truststore: ""`); permissive
self-signed trust is disabled.

Port 25 receives mail for provisioned domains. Ports 465 and 587 require SMTP
authentication for outbound mail; STARTTLS is required before AUTH on 587.
Roundcube uses verified IMAPS and authenticated STARTTLS submission with the
logged-in mailbox credentials. IMAP logins require TLS; private
LMTP delivery remains on port 24. Put webmail behind an HTTPS reverse proxy
before remote use, and keep Admin's secure-cookie production defaults. Webmail
marks its production session cookie Secure, whichever proxy is in front of it.

Chaos headers, XCLIENT, filename-renaming headers, default test users, and
optional report/analysis bots are disabled. Mailbox delivery uses LMTP to the selected backend;
durable queued outbound delivery and MX routing are enabled. ClamAV and Rspamd
are enabled with bounded scan requests: scanner outages and invalid results
return temporary `451` responses. Spam at or above score 15 is rejected;
`discardEnabled: false` prevents silent spam loss at higher scores. Virus
detection also rejects rather than discards. Optional discard policies stop
delivery, bots, relay, RAW webhooks and proxy DATA forwarding.
SQL authentication/directory outages return temporary failures, and unavailable
required SQL queries stop startup before mail listeners. Incompatible SQL queue
tables stop startup without replacing pending mail; see
[Queue persistence](../features/queue.md) before upgrading.
DKIM signing and report destinations must
be provisioned for your domains before production acceptance.

## Directory Structure

All suite-specific files are organized under `.suite/`:

```
.suite/
├── cfg/                  # Robin MTA configuration
│   ├── config.json5      # Read-only bootstrap for required config-store sync
│   ├── server.json5      # Server settings
│   ├── dovecot.json5     # Mailbox LMTP/SQL integration and IMAP proxy auth
│   ├── clamav.json5      # ClamAV virus scanning
│   ├── rspamd.json5      # Rspamd spam detection
│   ├── storage.json5     # Email storage
│   ├── queue.json5       # Queue settings
│   ├── relay.json5       # PostgreSQL queue backend
│   ├── properties.json5  # System properties
│   ├── client.json5      # Client defaults
│   └── log4j2.xml        # Logging (suite.log)
├── etc/                  # Application configurations
│   ├── rspamd/local.d/   # Rspamd overrides (Redis, DKIM signing, logging)
│   ├── roundcube/        # Verified TLS/submission and session-key configuration
│   ├── cyrus/            # Cyrus IMAP configuration (imapd.conf, cyrus.conf)
│   ├── imap-proxy/       # nginx IMAP proxy for Cyrus
│   ├── admin-gateway/    # Robin Admin gateway's Caddyfile, from the pinned release
│   └── dovecot/          # Dovecot configuration files
│       ├── conf.d/       # Dovecot config includes
│       ├── dovecot.conf  # Main Dovecot config
│       └── dovecot-sql.conf.ext  # SQL auth config
├── mailbox/              # Compose files for each mailbox backend
├── cyrus/                # Cyrus IMAP image
├── migration/            # Dovecot to Cyrus mailbox migration tool
├── secrets/              # Ignored database credentials and webmail encryption key
└── db-init/              # New-database initialization scripts
    ├── 00-create-roles.sh
    ├── 01-create-users.sql          # Tables and the demo's sample mailboxes
    ├── 02-create-roundcube-db.sql
    ├── 03-mail-domains-and-sender-grants.sql
    ├── 04-connection-limits.sql
    └── 99-finish.sh                 # Marks the database complete

# Shared with main project:
log/                      # Service logs, one folder each (log/robin/robin.log, ...)
store/
├── robin/                # Robin's message storage, including queued message bodies
└── dovecot/              # Mailboxes, with the Dovecot backend
```

Everything else that must survive is in named Docker volumes, not in `store/`:

| Volume | Holds |
|--------|-------|
| `suite-postgres-data` | PostgreSQL: users, configuration, queue rows, Admin and webmail data |
| `suite-cyrus-data` | Mailboxes, with the Cyrus backend |
| `suite-redis-data` | Rspamd's learned statistics and state |
| `suite-rspamd-data`, `suite-rspamd-store` | Rspamd's own data; Admin's Rspamd workspace |
| `suite-clamav-data` | ClamAV signatures, downloaded again if lost |

Robin Admin adds its own, and `robin-config` caches Robin's configuration. Back
them up with [the cold backup](suite-operations.md#cold-backup): a copy of
`store/` alone has no accounts and no queue.

## Mailbox Provisioning

A production database (`docker-compose.production.yaml` applied before the first
start) has no mailbox users or aliases. Provision real domains and mailbox users
through Admin before routing mail to it.

The demo profile creates three sample mailboxes, `tony@example.com`,
`pepper@example.com` and `happy@example.com`, and two aliases. Their passwords are
published in `.suite/db-init/01-create-users.sql`, and the demo relays mail for a
signed-in user to the internet. **Anyone who can reach a demo's submission or IMAP
port can sign in and send mail through it**: keep `MAIL_BIND` on `127.0.0.1`, and
before exposing the ports, change these passwords or delete the accounts in Admin.
Adding the production overlay later does not remove them; preflight reports them.

## Common Operations

### Start/Stop Suite
```bash
# Start
docker compose up -d

# Stop
docker compose down

# Named volumes and host data are retained by default; back them up before maintenance.
```

### Monitor Logs

**Robin MTA logs** (mounted to host):
```bash
# Current suite log
tail -f log/robin/robin.log

# Previous days
zcat log/robin/robin-20261011-1.log.gz

# Via API
curl "http://localhost:28090/logs?q=error"

# Via docker
docker logs -f suite-robin
```

**Other service logs** (via docker):
```bash
docker logs -f suite-dovecot      # or suite-cyrus and suite-imap-proxy
docker logs -f suite-postgres
docker logs -f suite-redis
docker logs -f suite-clamav
docker logs -f suite-rspamd
docker logs -f suite-roundcube
```

### Queue Management
```bash
# List queue
curl http://localhost:28090/client/queue/list

# Delete queued items, up to 1000 per run
curl -s "http://localhost:28090/client/queue/list?limit=1000" | \
  grep -o "data-uid='[^']*'" | cut -d"'" -f2 | sort -u | \
  while read uid; do
    curl -s -X POST -H "Content-Type: application/json" \
      -d "{\"uid\":\"$uid\"}" http://localhost:28090/client/queue/delete
  done
```

### Access Webmail
```
URL: http://localhost:8888
User: your provisioned mailbox address
Pass: your mailbox password
```

## Production Deployment

Before any shared or production deployment:

1. **Provision mailboxes** - Create real users and aliases; a new production database has none, while one first started as a demo still has the sample mailboxes with published passwords
2. **Provision independent secrets** - Generate database secret files and configure Admin, monitoring, agent and module secrets in `.suite/.env`
3. **Protect Robin Admin** - Keep the gateway on loopback behind a trusted reverse proxy/firewall; the co-located agent runs as root with Docker socket access
4. **Keep the installer disabled** unless required, and only enable it on a trusted host; it also has Docker socket access
5. **Protect private APIs** - Keep management endpoints unpublished and the shared suite network trusted; authenticated Admin reload remains pending
6. **Supply and renew TLS certificates** - Set `MAIL_HOSTNAME` and `MAIL_TLS_DIR`, and `MAIL_TLS_CA_FILE` for a company's own CA; validate the chain and monitor expiry
7. **Configure public DNS** - Publish MX, matching forward/reverse DNS, SPF and domain-specific DKIM/DMARC records
8. **Provision signing and reporting** - Configure DKIM keys and any intentionally enabled report bots
9. **Protect webmail** - Use an HTTPS reverse proxy; the default HTTP listener is loopback-only
10. **Review mail policy** - Tune message/rate limits and any RBL providers for the deployment
11. **Complete production acceptance** - Verify durable delivery/recovery, fresh-host restore, renewal and upgrades before live traffic

Processing safeguards are implemented. The
[operations guide](suite-operations.md) covers backup/recovery/upgrades and
existing-install migration. Public [Compose](../../examples/docker-compose/README.md)
and [Ansible](../../examples/ansible/README.md) examples reuse this baseline rather
than duplicate mail configuration. Deployment-specific production acceptance
remains before admitting live traffic.

## Testing

Integration tests run in a separate `.integration/` stack with their own
configuration, sample accounts, certificates, networks, and project-scoped data.
Do not run fault-injection tests against this suite:

```bash
docker compose --project-directory .integration --profile test run --build --rm integration-tests
```

For comprehensive testing documentation, see:
- **[Full Suite Testing Guide](../testing/full-suite.md)** - Detailed test cases and validation
- **[SMTP Test Cases](../testing/case-smtp.md)** - SMTP test case examples
- **[HTTP Test Cases](../testing/case-http.md)** - HTTP/API test case examples

## Related Documentation

- **[Getting Started](../user/getting-started.md)** - Robin basics
- **[Server Configuration](../user/server.md)** - Server setup
- **[Dovecot Integration](../lib/dovecot-sasl.md)** - Dovecot SASL
- **[Suite mailbox backends](suite-mailbox-backends.md)** - Dovecot or Cyrus IMAP
- **[Queue Management](../features/queue.md)** - Relay queue
- **[ClamAV](../features/clamav.md)** - Virus scanning
- **[Rspamd](../features/rspamd.md)** - Spam detection
- **[Endpoints](../features/endpoints.md)** - HTTP APIs
- **[Suite operations](suite-operations.md)** - Backups, restore, upgrades and TLS renewal

## Architecture Benefits

### Separation of Concerns
- **Robin MTA** - SMTP protocol and routing
- **Dovecot or Cyrus IMAP** - Mailbox storage and IMAPS/LMTP
- **PostgreSQL** - Shared state (auth + queue)
- **ClamAV/Rspamd** - Independent security layers
- **Redis** - Rspamd state

### Scalability
- Each component scales independently
- Network protocols (LMTP, SQL) work across containers
- Queued message bodies stay on the Robin node that accepted them; nodes sharing
  one queue table need distinct `queue.nodeId` values
  (see [Queue Management](../features/queue.md#running-several-nodes) and
  [Adding a Robin node](suite-operations.md#adding-a-robin-node))

### Security
- Multi-layer scanning (virus + spam)
- SQL-backed authentication
- TLS/STARTTLS support
- Queue persistence for reliability
