#!/bin/sh
# Streaming standby of suite-postgres (docker-compose.postgres-replica.yaml).
# An empty data directory is filled from the primary. A data directory that is
# not a standby's, such as a former primary's, is never started here. The
# standby logs in to the primary only as replicator, whose role and slot the
# primary keeps (replication-role.sh).
set -eu
. /etc/postgresql/suite-lib.sh

primary="${POSTGRES_PRIMARY_HOST:-postgres-backend}"
slot="${POSTGRES_STANDBY_SLOT:-suite_standby}"
check_secret postgres_replication_password || exit 1

sh /etc/postgresql/suite-hba.sh /etc/postgresql/suite-hba.conf false
chown postgres:postgres /var/log /var/lib/postgresql
chmod 0750 /var/log
pgbackrest_setup --server
# A primary on another host (docker-compose.postgres-remote-standby.yaml) is
# reached over TLS; PGSSLMODE and PGSSLROOTCERT apply to every connection to it.
if has_secret postgres_primary_ca; then
    check_secret postgres_primary_ca || exit 1
    install -o postgres -g postgres -m 0644 /run/secrets/postgres_primary_ca /etc/postgresql/primary-ca.crt
    export PGSSLROOTCERT=/etc/postgresql/primary-ca.crt
fi
sslmode="${PGSSLMODE:-prefer}"
passfile=/var/lib/postgresql/.pgpass-replication
(umask 077 && printf '*:*:*:replicator:%s\n' "$(cat /run/secrets/postgres_replication_password)" > "$passfile")
chown postgres:postgres "$passfile"
chmod 0600 "$passfile"

if [ ! -s "$PGDATA/PG_VERSION" ]; then
    if [ -e "$PGDATA" ] && [ -n "$(find "$PGDATA" -mindepth 1 -maxdepth 1 -print -quit)" ]; then
        echo "ERROR: $PGDATA is not empty and holds no PostgreSQL data; empty it to fill it from the primary" >&2
        exit 1
    fi
    echo "Filling the standby from $primary"
    # The primary creates the slot once it runs; the slot keeps the WAL the
    # standby still needs, up to the primary's max_slot_wal_keep_size.
    attempt=0
    while :; do
        if output="$(gosu postgres env PGPASSFILE="$passfile" psql -X -t -A \
            "host=$primary port=5432 user=replicator replication=true" \
            -c "READ_REPLICATION_SLOT $slot" 2>&1)"; then
            [ "${output%%|*}" = physical ] && break
            output="$primary has no replication slot $slot yet"
        fi
        if [ $((attempt % 6)) -eq 0 ]; then
            echo "Waiting for $primary: $output" >&2
        fi
        attempt=$((attempt + 1))
        sleep 5
    done
    # Copied beside the data directory and moved into place once marked as a
    # standby, so an interrupted copy is never mistaken for a primary's data.
    rm -rf "$PGDATA.copy"
    install -d -o postgres -g postgres -m 0700 "$(dirname "$PGDATA")"
    gosu postgres env PGPASSFILE="$passfile" pg_basebackup -h "$primary" -U replicator \
        -D "$PGDATA.copy" -X stream -S "$slot" --checkpoint=fast
    gosu postgres touch "$PGDATA.copy/standby.signal"
    rm -rf "$PGDATA"
    mv "$PGDATA.copy" "$PGDATA"
elif [ ! -f "$PGDATA/standby.signal" ]; then
    echo "ERROR: $PGDATA holds a primary's data, not a standby's: a promoted standby or a former primary." >&2
    echo "ERROR: Start it as suite-postgres, or empty the volume to fill it again from the primary (suite-operations.md)." >&2
    exit 1
fi

# The production primary's connection budget (docker-compose.production.yaml): a hot
# standby with fewer connections than its primary stops replaying WAL, and a
# promoted standby keeps Robin's reserved connections.
#
# A standby archives nothing, but with archive_mode on, promoting it marks the new
# timeline's history and WAL for archiving, so suite-postgres archives them later
# on this data; the repository is read-only here.
#
# A point-in-time restore leaves its target in the primary's postgresql.auto.conf,
# which a copy of its data holds too; a standby follows its primary past any target.
set -- postgres -c hba_file=/etc/postgresql/suite-hba.conf \
    -c "primary_conninfo=host=$primary port=5432 user=replicator passfile=$passfile application_name=$slot sslmode=$sslmode${PGSSLROOTCERT:+ sslrootcert=$PGSSLROOTCERT}" \
    -c "primary_slot_name=$slot" \
    -c "restore_command=pgbackrest archive-get %f \"%p\"" \
    -c recovery_target= -c recovery_target_lsn= -c recovery_target_name= \
    -c recovery_target_time= -c recovery_target_xid= \
    -c archive_mode=on -c "archive_command=pgbackrest archive-push %p" \
    -c logging_collector=on -c log_directory=/var/log -c log_filename=postgresql-standby.log \
    -c log_rotation_age=0 -c log_rotation_size=0 \
    -c max_connections=200 -c reserved_connections=40 -c idle_in_transaction_session_timeout=5min
exec /usr/local/bin/docker-entrypoint.sh "$@"
