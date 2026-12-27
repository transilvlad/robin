# Shared by the suite's PostgreSQL scripts for docker-compose.postgres-replica.yaml,
# which mounts it as /etc/postgresql/suite-lib.sh for them to source.
#
# Secrets: one a server needs to run stops it, such as the standby's replication
# password; one only the S3 copy needs is reported, and the server runs without
# that copy, as backup storage never decides whether PostgreSQL starts.

# Whether secret $1 was given, even as a dangling link.
has_secret() {
    [ -e "/run/secrets/$1" ] || [ -L "/run/secrets/$1" ]
}

# Fails, saying why, unless secret $1 is a non-empty regular file.
check_secret() {
    if [ ! -f "/run/secrets/$1" ] || [ ! -s "/run/secrets/$1" ]; then
        echo "ERROR: /run/secrets/$1 must be a non-empty regular file" >&2
        return 1
    fi
}

# Run as root before pgBackRest is used. docker-compose.postgres-s3.yaml passes
# the S3 repository's keys and cipher passphrase as a pgBackRest configuration
# secret, and the CA that signed its endpoint's certificate; only root may read
# them, so they are copied where pgBackRest, running as postgres, finds them.
# An empty CA secret, as init-secrets.sh creates, trusts the image's CAs.
# Fails when they cannot be used; with --server, says that PostgreSQL starts
# without them instead.
pgbackrest_setup() {
    if [ -z "${PGBACKREST_REPO2_TYPE:-}" ]; then
        return 0
    fi
    # conf.d/local holds no settings, for pgbackrest_repo 1.
    install -d -o postgres -g postgres -m 0700 /etc/pgbackrest/conf.d /etc/pgbackrest/conf.d/local
    if ! check_secret postgres_backup_s3 || ! check_ca_secret postgres_backup_s3_ca; then
        if [ "${1:-}" = --server ]; then
            echo "WARNING: PostgreSQL starts without the S3 repository's settings; archiving to it fails until they are fixed" >&2
            return 0
        fi
        return 1
    fi
    install -o postgres -g postgres -m 0600 /run/secrets/postgres_backup_s3 /etc/pgbackrest/conf.d/s3.conf
    if [ -s /run/secrets/postgres_backup_s3_ca ]; then
        install -o postgres -g postgres -m 0644 /run/secrets/postgres_backup_s3_ca /etc/pgbackrest/conf.d/s3-ca.crt
        printf '[global]\nrepo2-storage-ca-file=/etc/pgbackrest/conf.d/s3-ca.crt\n' > /etc/pgbackrest/conf.d/s3-ca.conf
    fi
}

# Fails, saying why, unless CA secret $1 is not given, empty, or a file of PEM
# certificates.
check_ca_secret() {
    if ! has_secret "$1" || { [ -f "/run/secrets/$1" ] && [ ! -s "/run/secrets/$1" ]; }; then
        return 0
    fi
    if [ ! -f "/run/secrets/$1" ] || ! grep -q -- '-----BEGIN CERTIFICATE-----' "/run/secrets/$1"; then
        echo "ERROR: /run/secrets/$1 must be empty, to trust the image's CAs, or hold PEM certificates" >&2
        return 1
    fi
}

# Runs pgBackRest with one repository alone: 1, the local one, or 2, the S3 one
# of docker-compose.postgres-s3.yaml. WAL is archived to each on its own
# (pgbackrest-archive-push.sh, pgbackrest-archive-s3.sh), so the other's
# settings are left out of the environment and the configuration files:
# conf.d/local holds none, and the S3 repository's are read from conf.d without
# the package's /etc/pgbackrest.conf, which names the local repository's path.
# The S3 repository takes its own lock and no local queue limit.
pgbackrest_repo() {
    repo="$1"
    shift
    (
        other=1
        if [ "$repo" = 1 ]; then
            other=2
            set -- --config-include-path=/etc/pgbackrest/conf.d/local "$@"
        else
            unset PGBACKREST_ARCHIVE_PUSH_QUEUE_MAX
            set -- --no-config --config-include-path=/etc/pgbackrest/conf.d --lock-path=/tmp/pgbackrest-s3 "$@"
        fi
        for name in $(env | sed -n "s/^\(PGBACKREST_REPO${other}_[A-Z0-9_]*\)=.*/\1/p"); do
            unset "$name"
        done
        exec pgbackrest "$@"
    )
}

# Whether a repository already belongs to a database: the local one by its
# files, and the S3 one of docker-compose.postgres-s3.yaml when it answers
# within 30 seconds. Run as root.
repository_in_use() {
    if [ -n "$(find /var/lib/pgbackrest/backup -mindepth 2 -maxdepth 2 -name backup.info -print -quit 2>/dev/null)" ]; then
        return 0
    fi
    [ -n "${PGBACKREST_REPO2_TYPE:-}" ] || return 1
    timeout 30 gosu postgres sh -c '. /etc/postgresql/suite-lib.sh; pgbackrest_repo 2 info --output=json' 2>/dev/null \
        | grep -q '"db":\[{'
}

# Kilobytes in a size such as 4GB: digits and MB, GB or TB, case ignored.
# Fails on anything else.
size_kb() {
    number="${1%??}"
    case "$number" in
        '' | 0* | *[!0-9]* | ?????????*) return 1 ;;
    esac
    case "$1" in
        *[Mm][Bb]) echo $((number * 1024)) ;;
        *[Gg][Bb]) echo $((number * 1024 * 1024)) ;;
        *[Tt][Bb]) echo $((number * 1024 * 1024 * 1024)) ;;
        *) return 1 ;;
    esac
}

# Runs a background job of a server again whenever it fails, logging why, after
# 5 seconds and then twice as long each time it fails again within 5 minutes,
# up to 5 minutes: supervise NAME COMMAND...
supervise() {
    name="$1"
    shift
    delay=5
    while :; do
        started="$(date +%s)"
        "$@" && return 0
        status=$?
        if [ $(($(date +%s) - started)) -ge 300 ]; then
            delay=5
        fi
        echo "WARNING: $name stopped with status $status; starting it again in $delay seconds" >&2
        sleep "$delay"
        delay=$((delay < 150 ? delay * 2 : 300))
    done
}
