#!/bin/bash
set -euo pipefail
umask 077

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
mkdir -p "$SCRIPT_DIR/secrets"
# Host accounts stop here, whatever group a file below is given.
if ! chmod 700 "$SCRIPT_DIR/secrets" 2>/dev/null; then
    echo "ERROR: $SCRIPT_DIR/secrets belongs to another user, as after an earlier run with sudo; nothing was changed." >&2
    echo "Rerun as root, which keeps every value: sudo bash $SCRIPT_DIR/init-secrets.sh" >&2
    exit 1
fi

# Compose mounts these files with the owner and mode they have on the host. Most
# are read by a container's root user. These are read by the service's own user,
# so each is given to that user's group; no other service mounts it but Robin,
# which reads it as root. Robin Admin reads Rspamd's controller passwords to
# register the suite's Rspamd, and the key Robin's bots post reports with.
reader_group() {
    case "$1" in
        rspamd_controller.inc | rspamd_redis.inc) echo 11333 ;;  # rspamd/rspamd
        roundcube_des_key) echo 33 ;;                             # www-data, roundcube/roundcubemail
        robin_admin_dkim_api_key | robin_admin_ingest_api_key | rspamd_controller_password | rspamd_enable_password)
            echo 1000 ;;                                          # node, robin-admin-server
    esac
}

# Docker Desktop's file sharing, on Windows, macOS and WSL's Windows drives,
# keeps no owners and lets every container read the files.
owners_apply=true
if [ "$(uname -s)" != Linux ]; then
    owners_apply=false
else
    case "$(stat -f -c %T "$SCRIPT_DIR/secrets" 2>/dev/null)" in
        v9fs | 9p | virtiofs | fuseblk) owners_apply=false ;;
    esac
fi

unreadable=()
protect() {
    local file="$SCRIPT_DIR/secrets/$1" group
    group="$(reader_group "$1")"
    # A file left by a run without sudo belongs to that user, and a container's
    # root with no capabilities, as the S3 store's, cannot read another user's file.
    if [ "$owners_apply" = true ] && [ "$(id -u)" = 0 ]; then
        chown 0 "$file"
    fi
    if [ -z "$group" ] || [ "$owners_apply" = false ]; then
        chmod 600 "$file"
    elif [ "$(stat -c %g "$file")" = "$group" ] || chgrp "$group" "$file" 2>/dev/null; then
        chmod 640 "$file"
    else
        chmod 600 "$file"
        unreadable+=("$1")
    fi
}
for name in postgres_password postgres_replication_password mta_db_password mailbox_db_password cyrus_admin_password roundcube_db_password roundcube_des_key rspamd_controller_password rspamd_enable_password redis_password robin_admin_dkim_api_key robin_admin_ingest_api_key garage_rpc_secret s3_access_key s3_secret_key; do
    file="$SCRIPT_DIR/secrets/$name"
    if [ -e "$file" ] && [ ! -f "$file" ]; then
        # Docker creates a directory in place of a secret file missing when the suite starts.
        echo "ERROR: existing secret is not a regular file: $file" >&2
        echo "If Docker created it as an empty directory, remove it and rerun this script." >&2
        exit 1
    fi
    if [ ! -e "$file" ]; then
        if [ "$name" = roundcube_des_key ]; then
            openssl rand -hex 12 | tr -d '\r' > "$file"
        elif [ "$name" = s3_access_key ]; then
            # The form Garage takes for a key of docker-compose.s3.yaml.
            printf 'GK%s\n' "$(openssl rand -hex 12 | tr -d '\r')" > "$file"
        else
            openssl rand -hex 32 | tr -d '\r' > "$file"
        fi
    elif [ ! -s "$file" ]; then
        echo "ERROR: existing secret file is empty: $file" >&2
        exit 1
    fi
    protect "$name"
done
# The S3 endpoint's CA for docker-compose.postgres-s3.yaml, the mail certificate's
# for production webmail and the modules' for production Robin Admin and Robin;
# empty trusts the image's CAs.
for name in postgres_backup_s3_ca mail_tls_ca module_tls_ca; do
    file="$SCRIPT_DIR/secrets/$name"
    if [ -e "$file" ] && [ ! -f "$file" ]; then
        # As above: a suite started before this script ran leaves a directory here.
        echo "ERROR: existing CA file is not a regular file: $file" >&2
        echo "If Docker created it as an empty directory, remove it and rerun this script." >&2
        exit 1
    fi
    if [ ! -e "$file" ]; then
        : > "$file"
    fi
done
for name in rspamd_controller_password rspamd_enable_password redis_password; do
    value="$(cat "$SCRIPT_DIR/secrets/$name")"
    if [ "${#value}" -ne 64 ] || [[ "$value" = *[!0-9a-fA-F]* ]]; then
        echo "ERROR: $name must contain exactly 64 hexadecimal characters." >&2
        exit 1
    fi
done

temporary="$(mktemp "$SCRIPT_DIR/secrets/.config.XXXXXX")"
trap 'rm -f "$temporary"' EXIT
ensure_config() {
    local name="$1" file="$SCRIPT_DIR/secrets/$1"
    shift
    printf "$@" > "$temporary"
    if [ -e "$file" ]; then
        if ! cmp -s "$temporary" "$file"; then
            echo "ERROR: derived secret config differs from its password files: $file" >&2
            echo "For an intentional rotation, remove only that derived file and rerun this script." >&2
            exit 1
        fi
    else
        cp "$temporary" "$file"
    fi
    protect "$name"
}
ensure_config rspamd_controller.inc 'password = "%s";\nenable_password = "%s";\n' \
    "$(cat "$SCRIPT_DIR/secrets/rspamd_controller_password")" \
    "$(cat "$SCRIPT_DIR/secrets/rspamd_enable_password")"
ensure_config rspamd_redis.inc 'servers = "redis-backend:6379";\npassword = "%s";\n' \
    "$(cat "$SCRIPT_DIR/secrets/redis_password")"
ensure_config redis_auth.conf 'aclfile /run/secrets/redis_auth.acl\n'
ensure_config redis_auth.acl 'user default reset on >%s ~* &* +@all\n' \
    "$(cat "$SCRIPT_DIR/secrets/redis_password")"
if [ "${#unreadable[@]}" -gt 0 ]; then
    echo "ERROR: only root can let the containers' users read these secret files: ${unreadable[*]}" >&2
    echo "Rerun as root, which keeps every value: sudo bash $SCRIPT_DIR/init-secrets.sh" >&2
    exit 1
fi
echo "Suite secret files are ready; existing values were not rotated."
echo "Set DB_PASSWORD and MONITOR_DB_PASSWORD independently in .suite/.env."
