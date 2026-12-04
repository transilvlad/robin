# Cyrus JMAP Suite Upgrade

Status: synthetic clone upgrade/rollback gate passed 2026-10-28; not promoted.
The default suite continues
using its existing Cyrus image/configuration. Webmail remains on Robin API.
Do not publish a new endpoint or rebuild the running mailbox service merely to
try these artifacts. Obtain a Docker/maintenance slot first.

## Version And Safety Gates

The synthetic rehearsal used Debian `3.6.1-4+deb12u5`, UID 101 / mail GID 8.
Verify the source version and numeric IDs before applying these steps elsewhere.
The new image preserves UID/GID and the existing
`/var/lib/cyrus/{config,mail,sieve}` layout. It adds Xapian under `search`.

Upstream recommends reaching 3.10.1 before 3.12, and 3.6.3 or 3.8.1 before 3.10.
Consequently the rehearsal sequence from this suite is **3.6.1 -> 3.8.8 -> 3.10.4
-> 3.12.4**, not a direct binary swap. Intermediate versions run only in the
unpublished rehearsal. Verify a running stage before advancing; investigate any
warnings rather than treating a completed process as an upgrade proof.

The reviewed upstream archive SHA-256 values, checked against official GitHub
release asset metadata on 2026-10-27, are:

| Version | SHA-256 |
| --- | --- |
| 3.8.8 | `13d10babf2e8bb753c5b8fe37328f6f9d43527539957561b840ebfa24a518b61` |
| 3.10.4 | `7ec307f26c7cf12cc59a2c9b59bef4186e51e0c31d933180558289f5ca837860` |
| 3.12.4 | `87a39e27208d9019f00608483d532eb05bd0d71394a6f3f8bb05a72833ad8d91` |

`.suite/cyrus/Dockerfile.jmap` permits only those version/hash pairs and builds
with two jobs, stack protection, FORTIFY and full RELRO. Its default 3.12.4 build
uses the same digest-pinned Ubuntu 26.04 LTS base for builder and runtime.
Intermediate releases explicitly select the reviewed digest-pinned Debian
Bookworm base. Mixed-distribution binaries or unreviewed bases are refused.
APT packages are updated during construction; this is not a reproducible distro
snapshot. Preserve exact built image IDs and package inventories, scan resulting
images and review updates before production.

The LTS rebuild addresses unresolved Bookworm library advisories found in the
previously accepted image. XML parsing is present in vCard/SVG handling and must
not be dismissed without checking the actual code path. Ubuntu's vendor packages
fix the identified original critical library advisories. The new build preserves
the observed `dependency.chardet=false` capability rather than automatically
enabling the newer optional library. This source change is not new image
acceptance: scan the exact result and repeat appropriate protocol, native-search,
actual-data and recovery gates before promotion.

## Authentication And Submission

The PAM helper continues calling Robin's canonical-user authentication API.
HTTP is explicitly added to its IMAP/Sieve service configuration. Canonical
addresses work only when Robin permits that user/password; there is no new
administrative mailbox impersonation. JMAP alias login is **not implemented**;
log in with the canonical address. IMAP alias login remains handled by the
existing nginx mail proxy. No database/flattened configuration is changed here.

**Cyrus JMAP Submission is deliberately blocked** with `sendmail: /bin/false`.
It can still advertise Submission capabilities; capability advertisement is not
a configured outbound route. Configure Webmail's explicit authenticated SMTP
route for sending and verify its own-domain/alias authorization separately.
There is no automatic SMTP fallback after an uncertain JMAP send.

The fixture proved Cyrus does not enforce requested Identity IDs itself. Do not
replace the blocked transport with a shared account or IP-trusted Robin relay.
Native submission remains a separate gate requiring a fail-closed relay that
binds Cyrus's original SMTP AUTH author to both envelope and parsed From header,
including Robin-authorized aliases. Alias sending must not be claimed from an
Identity/get response alone. This limitation must remain visible in Webmail UI.

## Cold Backup

Run from the repository root on the Linux Docker host or in WSL.
The helper requires Python 3.11+ and existing local images. It does not start,
stop, restart or delete services/volumes for you.

1. Record actual suite Compose inputs and running image IDs privately. Retain the
   original admin secret in protected backup storage; this helper does not copy
   secrets. Restrict snapshot storage (0700 directory/0600 files), encrypt it at
   rest and keep it outside the repository, bind mounts and source mail volume.
   In WSL, use a Linux filesystem for Unix mode enforcement, or separately review
   the NTFS/Windows ACLs; `umask` alone does not secure a Windows bind mount.
2. Enter maintenance and block external submission/logins. Drain active delivery
   and stop Robin, IMAP/JMAP proxies, Roundcube, Webmail and its worker; then stop
   Cyrus gracefully (120-second grace). Do not use kill/OOM/crash as quiescing.
   Containers remain stopped until an explicit operator restart.
3. For a whole-suite rollback, first use `.suite/recovery.py` as documented in
   the suite recovery guide. Its cold PostgreSQL + queue + payload backup is
   broader than this Cyrus-only snapshot. Do not restore just the mailboxes
   against an independently rewound or still-processing mail queue/database.
   Independently audit every effective runtime mount and referenced Compose
   include, entrypoint, configuration and secret against the protected backup.
   The earlier recovery helper could omit deployment inputs even when it wrote
   `COMPLETE`. The current helper records an expanded deployment-input inventory
   and private resolved Compose model, and rejects incomplete or incompatible
   restores before data writes. These guards are not acceptance of an earlier
   archive or a fresh current-suite recovery. Preserve local overlays such as
   `store/local`, all referenced inputs and exact images; restore from the
   audited effective runtime, not an unrelated dirty generic Compose chain.
   Live row previews are not a coordinated snapshot. Preserve all PostgreSQL
   physical files and state exactly which complete table-row sets were compared
   on restoration.
4. Take the Cyrus-specific snapshot:

```sh
python3 .suite/cyrus/upgrade.py snapshot \
  --container suite-cyrus --destination /secure-backups/cyrus-before-jmap
```

It refuses running/crashed Cyrus, listed application writers and other running
containers with a writable mount of the volume. It archives the whole data volume,
old configs and exact old image, preserves hardlinks/ownership, hashes every file,
and writes `COMPLETE` last. A failed snapshot is not usable. No automatic restart.
Checksums detect corruption, not malicious replacement: use only trusted backups.

## Build And Clone Rehearsal

For the automated **synthetic-data** gate, first build all three images below,
then run the following from the repository root in the exclusive Docker slot:

```sh
export CYRUS_LEGACY_IMAGE="$(docker inspect suite-cyrus --format '{{.Image}}')"
export JMAP_NGINX_IMAGE="$(docker image inspect nginx:alpine --format '{{.Id}}')"
bash .suite/cyrus/run-upgrade-rehearsal.sh
```

This reads the live container's image ID only. It creates unique
`robin-cyrus-legacy-*` / `robin-cyrus-candidate-*` projects with a private fake
Robin authentication directory, two synthetic canonical users and a disabled
mailbox. No real Robin DB, admin secret or live mail volume is mounted. It seeds
LMTP deliveries/attachments/folders/flags, takes a cold snapshot, verifies each
staged server and original UIDVALIDITY/UID/flags/date/raw inventory, tests the
final TLS/proxy/auth/size/rate boundaries and restart, then restores the old image
and pre-upgrade data into a fresh rollback volume and repeats the inventory.

The runner stops/removes only its own containers/networks on exit. Its exact new
volume names and a private `/tmp/robin-cyrus-rehearsal-*` evidence directory are
reported and retained for review; there is no volume prune. The evidence includes
synthetic credentials and must not be published. This synthetic
gate does **not** replace the actual suite-data clone rehearsal and maintenance
approval below. Preserve trusted production backups durably, not in `/tmp`.

Build the three allowlisted images **sequentially**, from the Robin root, once
the shared Docker slot is available. Do not use the legacy tag `:local`:

```sh
docker build -f .suite/cyrus/Dockerfile.jmap -t robin-suite-cyrus:3.8.8-jmap \
  --build-arg CYRUS_BASE_IMAGE=debian:bookworm-slim@sha256:99c0b25c46d0214d5a2091092e7908907dcaecd6a962cde0ac700acee222b6f3 \
  --build-arg CYRUS_VERSION=3.8.8 \
  --build-arg CYRUS_SHA256=13d10babf2e8bb753c5b8fe37328f6f9d43527539957561b840ebfa24a518b61 .suite/cyrus
docker build -f .suite/cyrus/Dockerfile.jmap -t robin-suite-cyrus:3.10.4-jmap \
  --build-arg CYRUS_BASE_IMAGE=debian:bookworm-slim@sha256:99c0b25c46d0214d5a2091092e7908907dcaecd6a962cde0ac700acee222b6f3 \
  --build-arg CYRUS_VERSION=3.10.4 \
  --build-arg CYRUS_SHA256=7ec307f26c7cf12cc59a2c9b59bef4186e51e0c31d933180558289f5ca837860 .suite/cyrus
docker build -f .suite/cyrus/Dockerfile.jmap -t robin-suite-cyrus:3.12.4-jmap .suite/cyrus

python3 .suite/cyrus/upgrade.py restore --snapshot /secure-backups/cyrus-before-jmap \
  --volume robin-cyrus-rehearsal-20261027
python3 .suite/cyrus/upgrade.py stage --snapshot /secure-backups/cyrus-before-jmap \
  --volume robin-cyrus-rehearsal-20261027 --image robin-suite-cyrus:3.8.8-jmap
```

Restore always creates a **new** labelled volume. Existing names, even empty
volumes, and the original source volume are refused. Offline stage runs are
networkless, 768 MiB/two CPUs, bound to the recorded image ID. They recover the
database, update indexes and quota; final stage builds conversations and search.
Do not proceed after a failed stage: retain its clone for diagnosis and restore
a fresh clone under another name.

The candidate's final-stage and rolling Xapian indexing use `squatter -Z` to
check actual GUID index entries rather than relying only on conversation/UID
checkpoint claims. A Webmail fixture failure contained an
original whose UID was covered by the checkpoint but whose GUID was absent from
Xapian. Fresh GUID-mode fixtures passed exact 1k/5k search-count checks; this does
not establish the underlying race or repair an already skipped index range.
Do not promote an old candidate image or declare an existing index repaired from
this configuration change alone. Rebuild the candidates and repeat the staged
clone, exact-count search and recovery checks. The default legacy Cyrus service
is not changed or restarted by these candidate files.

GUID checking alone proved insufficient: a later fresh 5k fixture again omitted
one indexed subject while preserving the exact original. The pinned 3.12.4
checkpoint code can mark the next new UID as indexed when an older attachment
resumes after releasing/reacquiring the mailbox lock. The local
`cyrus-xapian-attachment-checkpoint.patch` prevents advancing that gap marker
beyond the UID actually processed. It is applied only to 3.12.4; intermediate
versions retain their original source. Images record version-scoped metadata
`org.robin.cyrus.patchset.3.12.4=attachment-checkpoint-v1`, which `upgrade.py stage`
requires for the final stage; this does not claim that earlier versions are patched.
Old final-stage images are refused even if their upstream version/hash match.

The actual pinned checkpoint block plus Cyrus's compiled sequence-set library
reproduced the phantom UID in three cases; the patch passes all five cases,
including forward indexing. This is a local provider patch, not an upstream
release or a completed live verification. Fresh aggregate and staged clone
rehearsals remain mandatory before promotion.

Use `.suite/cyrus/rehearsal.yaml` with a unique project name. It has no published
ports, no restart policy and no `mailbox-backend`/`lmtp-backend` aliases. Only
Robin authentication uses the existing suite network; mail stays on the clone.
It expects these explicit local environment settings:

```sh
export CYRUS_SNAPSHOT_DIR=/secure-backups/cyrus-before-jmap
export CYRUS_REHEARSAL_VOLUME=robin-cyrus-rehearsal-20261027
export CYRUS_JMAP_IMAGE=robin-suite-cyrus:3.8.8-jmap
export JMAP_NGINX_IMAGE='<reviewed nginx image ID or digest>'
export JMAP_SERVER_NAME=jmap-rehearsal.test
export JMAP_TLS_DIR=/secure-local/cyrus-jmap-tls
```

The TLS directory must contain `fullchain.pem` and `privkey.pem` valid for
`jmap-rehearsal.test`; use a dedicated local CA for rehearsal, never disable TLS
verification. Keep its key and any probe credentials file out of Git and logs.

```sh
docker compose -p robin-cyrus-rehearsal-20261027 -f .suite/cyrus/rehearsal.yaml up -d --wait
python3 .suite/cyrus/upgrade.py verify-stage --snapshot "$CYRUS_SNAPSHOT_DIR" \
  --volume "$CYRUS_REHEARSAL_VOLUME" --container '<rehearsal Cyrus container name>'
docker compose -p robin-cyrus-rehearsal-20261027 -f .suite/cyrus/rehearsal.yaml down
python3 .suite/cyrus/upgrade.py compare --snapshot "$CYRUS_SNAPSHOT_DIR" \
  --volume "$CYRUS_REHEARSAL_VOLUME"
```

The small stage gate checks real admin-authenticated IMAP inventory, LMTP/Sieve
greetings and unauthenticated JMAP denial, then records the verified version.
It does not prove every user's ACLs, message flags or Sieve execution. Before
advancing, run broader read/IMAP checks and inspect private error logs. Repeat
`stage` + start/verify/stop/compare for **3.10.4**, then **3.12.4**. The next stage
refuses to run until the previous running version passed `verify-stage`.
Message comparison checks every original numbered message path and raw hash;
neither body nor subject is printed. Metadata/flags/UIDVALIDITY require protocol
comparison too, and are not implied by raw-byte equality.

At final stage run `.suite/cyrus/probe.py` from a transient Python-capable client
on the rehearsal network with the local CA and credentials mounted read-only:

```sh
python3 probe.py --base-url https://jmap-rehearsal.test:8443 \
  --ca-file /run/test-ca.pem --credentials-file /run/test-credentials.json
```

The credentials file has `username` and `password` keys; never put passwords in
command arguments. Probe checks verified TLS, same-origin discovery/URLs, wrong
password, anonymous access, hostile Host/Origin, same-origin browser access,
no-store, canonical account and actual Mailbox/Email reads. It logs counts only.
Also test bad CA/wrong TLS name, 413 upload bounds, 429 request throttling,
unpublished ports, cross-user/blob denial, actual LMTP delivery/IMAP flags,
ManageSieve filtering, restart persistence, ACLs and independent SMTP/alias send.
Use only synthetic example.test mutations/deliveries. No external mail.

## Protected Endpoint And Promotion

Only after review and all rehearsal/protocol gates pass:

1. Take a fresh quiesced snapshot if the live suite has accepted writes since
   the rehearsal snapshot. Repeat the validated upgrade on a fresh clone; do not
   promote a stale rehearsal copy over newer live mail.
2. Set `CYRUS_JMAP_IMAGE` to the reviewed 3.12.4 image and
   `CYRUS_PROMOTED_VOLUME` to the verified upgraded clone, **not**
   `suite-cyrus-data`. Append `.suite/mailbox/cyrus.jmap.yaml` as the final
   top-level Compose overlay after the existing suite files. Paths in this
   overlay are relative to `.suite`, not `mailbox/`.
3. Supply reviewed `JMAP_NGINX_IMAGE`, `JMAP_SERVER_NAME` and `JMAP_TLS_DIR`.
   Render/check the merged configuration privately before `up --no-build`.
   Review service mounts, volume name and image IDs; never dump secret envs to
   shared logs. Preserve the existing IMAP proxy and Robin LMTP aliases/port 24.
4. Start Cyrus and the protected proxy only, check health/canonical access, then
   resume delivery and other clients deliberately. Main Webmail mode stays Robin.
5. Internal TLS discovery is `https://jmap-backend:8443/.well-known/jmap` with
   the default server name. Trust its CA explicitly in the Webmail deployment.
   Raw backend port 8008 is unpublished and belongs to the trusted suite network;
   do not accept a public URL pointing at it. No CORS wildcard or auth bypass.
6. External access is an additional decision: set an explicit public hostname,
   real certificate and bind address, then append `cyrus.jmap.public.yaml`.
   Only TLS 1.2/1.3 is exposed. Test discovery/advertised origins, Host rejection,
   browser Origin policy, auth barrier, connection/request limits and 30 MiB body
   limit first. Streaming requests have a 65-second upstream idle timeout and
   must reconnect; do not claim a durable push implementation from that route.

The proxy strips untrusted forwarding headers, never retries upstream writes,
does not cache responses, and logs only status/method/size/duration. nginx warning
logs can still contain operational request details; restrict access and retention.
Do not configure a trusted public endpoint on an untrusted shared Docker network.

## Rollback

Stop ingress, producers and Cyrus again. Preserve any post-promotion deliveries
and reconcile the queue before rollback; blindly restoring an old snapshot loses
new mail. Restore the immutable pre-upgrade snapshot into a **new**
`robin-cyrus-rollback-*` volume using `upgrade.py restore`. Remove the JMAP/public
overlays, point the legacy Cyrus volume definition at the new rollback volume,
and select the snapshot's exact old `image_id` with builds/pulls disabled. Use
its saved `imapd.conf` and `cyrus.conf` and the original admin secret. Render,
review, start and verify before opening ingress. Never run 3.6 against any
upgraded clone. Never delete the original/snapshot/promoted volumes as cleanup.

Rehearsal cleanup is `docker compose ... down` without `-v`; retain data until
the operator explicitly approves removal of that exact new labelled volume.
There is no global prune/reset, Docker restart or automatic main-mode switch.

## Evidence To Record Before Approval

- [x] Exclusive Docker slot granted; released after fixture cleanup.
- [x] Pinned source builds and config lint on all three synthetic stages.
- [x] Synthetic cold snapshot, new-volume restore and old-image rollback.
- [x] All three staged upgrades and running daemon gates.
- [x] Synthetic raw bytes, IMAP UIDVALIDITY/UID/flags/date/folder checks after restart.
- [x] Two-user IMAP isolation and disabled/alias/wrong-password denial.
- [x] TLS/Host/Origin/auth/size/rate-limit checks and canonical JMAP reads.
- [ ] Production base-image/package security review and immutable deployment pins.
- [ ] Actual suite-data cold backup, separately protected admin secret and clone gate.
- [ ] Actual shared ACL/Sieve execution/quota/subscription and SMTP/alias gates.
- [ ] Evidence review and approved maintenance promotion.

Local static tests: `python3 -m unittest discover -s .suite/tests -v`.
Docker tests are intentionally not implied by these mocked unit tests.

### Synthetic Rehearsal

The synthetic rehearsal exercised snapshot, staged upgrades, rollback and
protocol validation. It does not replace the actual-data, security and
maintenance gates above. Reproduce it using [Build And Clone Rehearsal](#build-and-clone-rehearsal).

One nonfatal 3.12 config-lint warning remains: legacy `prometheus_update_freq`
is deprecated in favor of `prometheus_service_update_freq`. The shared legacy
config remains unchanged to preserve the older suite. Review this versioned
setting with the actual-data promotion. Strict archive checks also reject
absolute/parent-relative symlinks: inspect any real Sieve layout rather than
weakening the restore guard to make a backup pass.

## Upstream References

- [3.12 upgrade guide](https://www.cyrusimap.org/3.12/imap/download/upgrade.html)
- [3.10 upgrade guide](https://www.cyrusimap.org/3.10/imap/download/upgrade.html)
- [3.8 upgrade guide](https://www.cyrusimap.org/3.8/imap/download/upgrade.html)
- [JMAP setup](https://www.cyrusimap.org/3.12/imap/download/installation/http/jmap.html)
- [SMTP backend semantics](https://www.cyrusimap.org/3.12/imap/reference/manpages/configs/imapd.conf.html#std-cyrusman-imapd.conf-5)
- [Official release metadata](https://api.github.com/repos/cyrusimap/cyrus-imapd/releases/tags/cyrus-imapd-3.12.4)

Checked 2026-10-27; version-specific docs are not proof of deployed behavior.
