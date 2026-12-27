#!/bin/sh
set -eu

chown postgres:postgres /var/log
chmod 0750 /var/log
if [ -L /var/log/postgresql.log ] || { [ -e /var/log/postgresql.log ] && [ ! -f /var/log/postgresql.log ]; }; then
    echo "ERROR: PostgreSQL active log must be a regular file, not a link or special file" >&2
    exit 1
fi
if [ -f /var/log/postgresql.log ]; then
    chown postgres:postgres /var/log/postgresql.log
fi

unfinished=/var/lib/postgresql/suite-init-unfinished

# "docker compose run --rm --no-deps suite-postgres check-data", with
# suite-postgres stopped: the rows in each table of a directory refused below.
# A database it cannot read makes the listing incomplete, which is an error.
if [ "${1:-}" = check-data ]; then
    if [ ! -s "$PGDATA/PG_VERSION" ] || [ "$(cat "$unfinished" 2>/dev/null)" != "$PGDATA" ]; then
        echo "ERROR: $PGDATA is not marked as unfinished, so start suite-postgres and look there" >&2
        exit 1
    fi
    gosu postgres pg_ctl -D "$PGDATA" -o "-c listen_addresses=" -l /tmp/check-data.log -w start >/dev/null || {
        cat /tmp/check-data.log >&2
        echo "ERROR: PostgreSQL cannot start on $PGDATA, so its data could not be read" >&2
        exit 1
    }
    status=0
    unread=
    databases="$(gosu postgres psql -X -At -U "${POSTGRES_USER:-postgres}" -d template1 \
        -c "SELECT datname FROM pg_database WHERE datname <> 'template0' ORDER BY 1")" || status=1
    while IFS= read -r database; do
        [ -n "$database" ] || continue
        gosu postgres psql -X -At -F ' ' -v ON_ERROR_STOP=1 -U "${POSTGRES_USER:-postgres}" -d "$database" -c "
            SELECT current_database(), relid::regclass, (xpath('/row/count/text()',
                query_to_xml(format('SELECT count(*) FROM %s', relid::regclass), false, true, '')))[1] AS rows
            FROM pg_stat_user_tables ORDER BY 2" < /dev/null || { status=1; unread="$unread $database"; }
    done <<EOF
$databases
EOF
    gosu postgres pg_ctl -D "$PGDATA" -m fast -w stop >/dev/null || status=1
    if [ "$status" = 0 ]; then
        echo "Checked $PGDATA: the rows of every table are listed above; no line means no table."
    else
        echo "ERROR: This listing of $PGDATA is incomplete: not everything could be read${unread:+, in:$unread}." >&2
        echo "ERROR: Do not take it for empty, and do not remove its volume." >&2
    fi
    exit "$status"
fi

# The image runs the suite's db-init scripts once, on an empty volume. If one
# fails, the next start would skip them all and serve a database without roles
# or tables. So what they need is checked before the database is created, and a
# mark names the data directory they are to complete; db-init/99-finish.sh
# removes it. A directory is refused only while the mark names it and nothing
# shows that PostgreSQL ever served it: another major version, a restored backup
# and a copy of a standby are not what the mark is about.
if [ "${1:-}" = postgres ] && [ -f /docker-entrypoint-initdb.d/00-create-roles.sh ]; then
    # In memory, so the copies are gone whenever the container stops.
    copies=/dev/shm/suite-db-init
    rm -rf "$copies"

    # PostgreSQL data of any major version, in any layout the image has used.
    any_data() {
        [ -n "$(find /var/lib/postgresql "$PGDATA" -maxdepth 3 -name PG_VERSION -print -quit 2>/dev/null)" ]
    }
    # A restore or a copy leaves these files. The last start's options are the
    # image's own, without a TCP address, until PostgreSQL first starts for real.
    was_served() {
        for name in backup_label backup_label.old recovery.signal standby.signal; do
            [ ! -e "$PGDATA/$name" ] || return 0
        done
        [ -s "$PGDATA/postmaster.opts" ] && ! grep -q '"listen_addresses="' "$PGDATA/postmaster.opts"
    }

    server_running() {
        ! grep -qsx postgres /proc/[0-9]*/comm || return 0
        pg_isready -q -h /var/run/postgresql
        [ "$?" -lt 2 ]
    }

    if [ ! -s "$PGDATA/PG_VERSION" ]; then
        # A first start that failed in this same container leaves its socket's
        # lock file, whose process number may since belong to another process.
        if [ -e /var/run/postgresql/.s.PGSQL.5432.lock ] && ! server_running; then
            rm -f /var/run/postgresql/.s.PGSQL.5432 /var/run/postgresql/.s.PGSQL.5432.lock
        fi
        # Read here by root, as only root can read the files, and handed to the
        # scripts, which run as postgres, in a folder only postgres can enter.
        install -d -o postgres -g postgres -m 0700 "$copies"
        valid=true
        for name in postgres_password mta_db_password mailbox_db_password roundcube_db_password; do
            if [ ! -f "/run/secrets/$name" ] || [ "$(tr -d '\r\n' < "/run/secrets/$name" | wc -c)" -lt 32 ]; then
                echo "ERROR: secrets/$name must be a file of at least 32 characters; run sudo bash .suite/init-secrets.sh" >&2
                valid=false
            elif [ "$name" != postgres_password ]; then
                install -o postgres -g postgres -m 0400 "/run/secrets/$name" "$copies/$name"
            fi
        done
        for name in DB_PASSWORD MONITOR_DB_PASSWORD; do
            eval "value=\${$name:-}"
            if [ "${#value}" -lt 32 ]; then
                echo "ERROR: $name in .suite/.env must have at least 32 characters" >&2
                valid=false
            fi
        done
        if [ "$valid" = false ]; then
            rm -rf "$copies"
            echo "ERROR: No database was created. Correct these settings and start PostgreSQL again." >&2
            exit 1
        fi
        if ! any_data; then
            printf '%s\n' "$PGDATA" > "$unfinished"
            # The folder too, which root owns in a bind mount: 99-finish.sh, run
            # as postgres, removes the mark from it.
            chown postgres:postgres /var/lib/postgresql "$unfinished"
        fi
    elif [ -e "$unfinished" ] && [ "$(cat "$unfinished")" = "$PGDATA" ]; then
        if was_served; then
            rm -f "$unfinished"
        else
            echo "ERROR: Not starting $PGDATA: the first start, which created it, stopped before the suite's" >&2
            echo "ERROR: roles and tables were complete. Its first error is earlier in this log, or in log/postgres." >&2
            echo "ERROR: Nothing has been removed. Before you remove anything, check whether it holds data," >&2
            echo "ERROR: with these commands in the checkout's .suite folder:" >&2
            echo "ERROR:   docker compose stop suite-postgres" >&2
            echo "ERROR:   docker compose run --rm --no-deps suite-postgres check-data" >&2
            echo "ERROR: What to do then: \"If PostgreSQL's first start fails\" in doc/developer/robin-suite.md" >&2
            exit 1
        fi
    fi
fi

# Optional WAL archiving and streaming standby (docker-compose.postgres-replica.yaml).
# pgBackRest commands run as postgres, e.g. a restore with
# "docker compose run --rm --no-deps suite-postgres pgbackrest restore".
if [ "${POSTGRES_WAL_ARCHIVE:-false}" = true ] || [ "${1:-}" = pgbackrest ]; then
    if ! command -v pgbackrest >/dev/null 2>&1; then
        echo "ERROR: WAL archiving needs the suite PostgreSQL image with pgBackRest (etc/postgres/Dockerfile)" >&2
        exit 1
    fi
    . /etc/postgresql/suite-lib.sh
    # The repository may be on a network share that squashes root, where chown
    # fails. Backup storage must not decide whether PostgreSQL starts: while
    # archiving fails, WAL waits in pg_wal and pg_stat_archiver counts failures.
    if ! { chown postgres:postgres /var/lib/pgbackrest && chmod 0750 /var/lib/pgbackrest; } 2>/dev/null; then
        if gosu postgres test -w /var/lib/pgbackrest -a -x /var/lib/pgbackrest; then
            echo "WARNING: Cannot give /var/lib/pgbackrest to postgres; postgres can write there, so archiving works" >&2
        else
            echo "WARNING: postgres (uid $(id -u postgres)) cannot write to /var/lib/pgbackrest: WAL archiving and backups to it fail until it can" >&2
        fi
    fi
    if [ "${1:-}" = pgbackrest ]; then
        pgbackrest_setup
        exec gosu postgres "$@"
    fi
    pgbackrest_setup --server
    # A new database cannot archive to a repository that belongs to another, and
    # an empty volume beside one is most often the wrong volume after a failover:
    # the suite would start on a database without its users, domains or queue.
    if [ "${1:-}" = postgres ] && [ ! -s "$PGDATA/PG_VERSION" ] && repository_in_use; then
        echo "ERROR: Not creating a database in $PGDATA: this volume is empty, and the pgBackRest repository belongs to another database." >&2
        echo "ERROR: After a failover, POSTGRES_DATA_VOLUME in .suite/.env must name the volume the promoted standby ran on." >&2
        echo "ERROR: To restore into this volume, or to start a new database on a new repository, see" >&2
        echo "ERROR: \"PostgreSQL standby and point-in-time recovery\" in doc/developer/suite-operations.md" >&2
        # Nothing was created, so the volume is left without a mark for it.
        [ "$(cat "$unfinished" 2>/dev/null)" != "$PGDATA" ] || rm -f "$unfinished"
        exit 1
    fi
    if [ -e /var/lib/postgresql/pgbackrest-archive-gap ]; then
        since="$(cat /var/lib/postgresql/pgbackrest-archive-gap)"
        echo "WARNING: The WAL archive has a gap: ${since:-the data volume was too full to record since when}" >&2
        echo "WARNING: Take a full backup, then remove /var/lib/postgresql/pgbackrest-archive-gap" >&2
    fi
    if [ -n "${PGBACKREST_REPO2_TYPE:-}" ]; then
        # WAL waiting for the S3 repository, on the data volume beside pg_wal.
        install -d -o postgres -g postgres -m 0700 /var/lib/postgresql/pgbackrest-s3-queue
        if ! size_kb "${POSTGRES_S3_QUEUE_MAX:-4GB}" >/dev/null; then
            echo "WARNING: POSTGRES_S3_QUEUE_MAX must be a size such as 4GB, not ${POSTGRES_S3_QUEUE_MAX}; the S3 queue holds up to 4GB" >&2
        fi
    fi
    set -- "$@" -c hba_file=/etc/postgresql/suite-hba.conf \
        -c archive_mode=on \
        -c "archive_command=sh /etc/postgresql/suite-pgbackrest-archive-push.sh %p" \
        -c "archive_timeout=${POSTGRES_ARCHIVE_TIMEOUT:-60}" \
        -c "max_slot_wal_keep_size=${POSTGRES_MAX_SLOT_WAL_KEEP_SIZE:-8GB}"
fi

# Optional TLS (docker-compose.postgres-tls.yaml): PostgreSQL requires a private key it owns.
if [ "${POSTGRES_TLS_REQUIRED:-false}" = true ] || \
    [ -e /run/secrets/postgres_tls_cert ] || [ -L /run/secrets/postgres_tls_cert ] || \
    [ -e /run/secrets/postgres_tls_key ] || [ -L /run/secrets/postgres_tls_key ]; then
    if [ ! -f /run/secrets/postgres_tls_cert ] || [ ! -s /run/secrets/postgres_tls_cert ] || \
        [ ! -f /run/secrets/postgres_tls_key ] || [ ! -s /run/secrets/postgres_tls_key ]; then
        echo "ERROR: PostgreSQL TLS needs both a certificate and a private key" >&2
        exit 1
    fi
    install -d -o postgres -g postgres -m 0700 /etc/postgresql/tls
    install -o postgres -g postgres -m 0644 /run/secrets/postgres_tls_cert /etc/postgresql/tls/server.crt
    install -o postgres -g postgres -m 0600 /run/secrets/postgres_tls_key /etc/postgresql/tls/server.key
    set -- "$@" -c ssl=on \
        -c ssl_cert_file=/etc/postgresql/tls/server.crt \
        -c ssl_key_file=/etc/postgresql/tls/server.key \
        -c ssl_min_protocol_version=TLSv1.2
fi

# With WAL archiving, client authentication depends on TLS, decided above. The
# standby's replication role and slot are kept, and queued WAL is pushed to the
# S3 repository, in the background, each started again whenever it fails;
# detached, so Compose's init process, not PostgreSQL, adopts them.
if [ "${POSTGRES_WAL_ARCHIVE:-false}" = true ]; then
    tls=false
    case " $* " in *" ssl=on "*) tls=true ;; esac
    sh /etc/postgresql/suite-hba.sh /etc/postgresql/suite-hba.conf "$tls"
    (supervise replication-role.sh sh /etc/postgresql/suite-replication-role.sh &)
    if [ -n "${PGBACKREST_REPO2_TYPE:-}" ]; then
        (supervise pgbackrest-archive-s3.sh gosu postgres sh /etc/postgresql/suite-pgbackrest-archive-s3.sh &)
    fi
fi

exec /usr/local/bin/docker-entrypoint.sh "$@"
