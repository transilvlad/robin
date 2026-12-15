#!/bin/sh
# Client authentication for docker-compose.postgres-replica.yaml, written as
# root by the PostgreSQL entrypoints at every start: hba.sh FILE TLS, where TLS
# is "true" when this server has a certificate.
#
# The superuser logs in only through the socket (docker compose exec). Other
# containers on the suite's network log in with a password, as without the
# overlay. Every other address is another host, such as a standby or Robin node
# reaching a port published by docker-compose.postgres-remote-standby.yaml: with
# TLS it must use TLS, and without TLS it cannot replicate. Docker's gateway
# counts as another host, since a published port can reach PostgreSQL through
# it (Docker's userland proxy, rootless Docker). Streaming replication takes
# only the replicator role.
set -eu

file="$1"
tls="$2"
superuser="${POSTGRES_USER:-postgres}"

# Default routes' gateways, from the kernel's tables: IPv4 in little-endian hex,
# IPv6 as 32 hex digits.
gateways() {
    if [ -r /proc/net/route ]; then
        while read -r _ destination gateway _; do
            if [ "$destination" = 00000000 ] && [ "$gateway" != 00000000 ]; then
                # shellcheck disable=SC2046
                printf '%d.%d.%d.%d/32\n' $(printf '%s\n' "$gateway" |
                    sed 's/^\(..\)\(..\)\(..\)\(..\)$/0x\4 0x\3 0x\2 0x\1/')
            fi
        done < /proc/net/route
    fi
    if [ -r /proc/net/ipv6_route ]; then
        while read -r destination length _ _ gateway _; do
            if [ "$destination" = 00000000000000000000000000000000 ] && [ "$length" = 00 ] &&
                [ "$gateway" != 00000000000000000000000000000000 ]; then
                printf '%s/128\n' "$(printf '%s\n' "$gateway" | sed 's/..../&:/g; s/:$//')"
            fi
        done < /proc/net/ipv6_route
    fi
}

{
    echo "# Written by suite-hba.sh at every start; edits are lost."
    echo "# TYPE    DATABASE     USER        ADDRESS          METHOD"
    echo "local     all          all                          trust"
    echo "host      all          all         127.0.0.1/32     trust"
    echo "host      all          all         ::1/128          trust"
    echo "local     replication  all                          trust"
    echo "host      replication  all         127.0.0.1/32     trust"
    echo "host      replication  all         ::1/128          trust"
    echo "host      all          $superuser    all              reject"
    for gateway in $(gateways | sort -u); do
        if [ "$tls" = true ]; then
            echo "hostnossl all          all         $gateway   reject"
            echo "hostnossl replication  all         $gateway   reject"
        else
            echo "host      replication  all         $gateway   reject"
        fi
    done
    if [ "$tls" = true ]; then
        echo "hostssl   replication  replicator  all              scram-sha-256"
        echo "host      all          all         samenet          scram-sha-256"
        echo "hostssl   all          all         all              scram-sha-256"
    else
        echo "host      replication  replicator  samenet          scram-sha-256"
        echo "host      all          all         all              scram-sha-256"
    fi
} > "$file"
chmod 0644 "$file"
