#!/bin/sh
# Started as root in the background by the primary's entrypoint
# (docker-compose.postgres-replica.yaml) at every start, and started again
# whenever it fails. Once PostgreSQL takes connections, it gives the replicator
# role the password in its secret, so the standby logs in only as replicator and
# never needs the superuser's password. Then, each minute, it keeps the
# standby's replication slot. The slot reserves no WAL until a standby first
# uses it. A standby that falls more than max_slot_wal_keep_size behind loses
# the slot for good: PostgreSQL invalidates it, and the standby replays WAL
# from the archive only. Such a slot is created afresh while no standby uses
# it, and the standby streams again once it has caught up from the archive.
set -u
. /etc/postgresql/suite-lib.sh

slot="${POSTGRES_STANDBY_SLOT:-suite_standby}"
if ! check_secret postgres_replication_password; then
    echo "WARNING: The standby cannot log in to this primary until the replication password is fixed" >&2
    exit 0
fi
# Read by psql's \getenv, never from its command line.
REPLICATION_PASSWORD="$(cat /run/secrets/postgres_replication_password)"
export REPLICATION_PASSWORD

query() {
    gosu postgres psql -X -q -t -A -v ON_ERROR_STOP=1 -d postgres -v slot="$slot" 2>&1
}

attempt=0
while :; do
    if output="$(query <<'SQL'
-- Keep the password out of the server's statement and error logs.
SET log_statement = 'none';
SET log_min_error_statement = 'panic';
\getenv password REPLICATION_PASSWORD
SELECT pg_is_in_recovery() AS recovering \gset
\if :recovering
\echo recovering
\quit
\endif
SELECT 'CREATE ROLE replicator WITH LOGIN REPLICATION'
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'replicator') \gexec
SELECT format('ALTER ROLE replicator WITH LOGIN REPLICATION NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD %L',
              :'password') \gexec
SQL
    )" && [ "$output" != recovering ]; then
        echo "Replication role replicator is ready"
        break
    fi
    # PostgreSQL starts, recovers or restores first; report what blocks it each minute.
    if [ $((attempt % 12)) -eq 11 ]; then
        echo "Waiting to create the replication role: ${output:-no output}" >&2
    fi
    attempt=$((attempt + 1))
    sleep 5
done
unset REPLICATION_PASSWORD

while :; do
    if output="$(query <<'SQL'
SELECT count(*) AS lost FROM pg_replication_slots
WHERE slot_name = :'slot' AND NOT active AND (wal_status = 'lost' OR invalidation_reason IS NOT NULL) \gset
\if :lost
SELECT pg_drop_replication_slot(:'slot');
\echo recreated
\endif
SELECT 'created' FROM pg_create_physical_replication_slot(:'slot')
WHERE NOT EXISTS (SELECT FROM pg_replication_slots WHERE slot_name = :'slot');
SQL
    )"; then
        case "$output" in
            *recreated*)
                echo "WARNING: Replication slot $slot was invalidated, as the standby fell more than max_slot_wal_keep_size behind;" \
                    "created it again, and the standby streams once it has caught up from the archive" >&2
                ;;
            *created*) echo "Created replication slot $slot" ;;
        esac
    else
        echo "WARNING: Cannot keep replication slot $slot: $output" >&2
    fi
    sleep 60
done
