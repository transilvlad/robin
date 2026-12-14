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

# Optional WAL archiving and streaming standby (docker-compose.postgres-replica.yaml).
if [ "${POSTGRES_WAL_ARCHIVE:-false}" = true ]; then
    if ! command -v pgbackrest >/dev/null 2>&1; then
        echo "ERROR: WAL archiving needs the suite PostgreSQL image with pgBackRest (etc/postgres/Dockerfile)" >&2
        exit 1
    fi
    chown postgres:postgres /var/lib/pgbackrest
    chmod 0750 /var/lib/pgbackrest
    set -- "$@" -c hba_file=/etc/postgresql/suite-hba.conf \
        -c archive_mode=on \
        -c "archive_command=pgbackrest archive-push %p" \
        -c "archive_timeout=${POSTGRES_ARCHIVE_TIMEOUT:-60}" \
        -c "max_slot_wal_keep_size=${POSTGRES_MAX_SLOT_WAL_KEEP_SIZE:-8GB}"
fi

exec /usr/local/bin/docker-entrypoint.sh "$@"
