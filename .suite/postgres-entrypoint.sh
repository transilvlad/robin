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

exec /usr/local/bin/docker-entrypoint.sh "$@"
