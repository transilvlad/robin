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
