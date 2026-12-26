#!/bin/sh
set -eu

for file in /run/secrets/redis_auth.conf /run/secrets/redis_auth.acl /etc/redis/suite-production.conf; do
    if [ ! -s "$file" ]; then
        echo "ERROR: Required Redis configuration is missing or empty: $file" >&2
        exit 1
    fi
done

# Starting AOF mode over an RDB-only dataset can silently start an empty database.
if [ ! -s /data/appendonlydir/appendonly.aof.manifest ]; then
    # A first start that failed leaves only the redis.conf written below.
    existing="$(find /data -mindepth 1 -maxdepth 1 ! -name redis.conf -print -quit)"
    if [ -n "$existing" ]; then
        echo "ERROR: Existing Redis state requires verified AOF conversion before production startup; preserve the data and follow suite-operations.md" >&2
        exit 1
    fi
fi

if [ ! -f /data/redis.conf ]; then
    printf 'loglevel warning\nprotected-mode yes\n' > /data/redis.conf
fi

if [ "$(id -u)" != 0 ]; then
    exec redis-server /data/redis.conf \
        --include /run/secrets/redis_auth.conf \
        --include /etc/redis/suite-production.conf
fi

# This command replaces the image entrypoint, which would otherwise drop root.
# Copy the configuration, including owner-only secret files, for the redis
# user, give it data written by earlier root-run releases, then run Redis
# without root. The copied ACL replaces the secret path named in redis_auth.conf.
runtime=/run/redis-suite
install -d -o redis -g redis -m 0700 "$runtime"
for file in /run/secrets/redis_auth.conf /run/secrets/redis_auth.acl /etc/redis/suite-production.conf; do
    install -o redis -g redis -m 0600 "$file" "$runtime/${file##*/}"
done
find /data ! -user redis -exec chown -h redis:redis {} +
# BusyBox has a setpriv that cannot set the user.
if setpriv --reuid redis --regid redis --clear-groups true >/dev/null 2>&1; then
    set -- setpriv --reuid redis --regid redis --clear-groups
elif command -v gosu >/dev/null 2>&1; then
    set -- gosu redis
elif command -v su-exec >/dev/null 2>&1; then
    set -- su-exec redis
else
    echo "ERROR: The Redis image has no setpriv, gosu or su-exec to drop root" >&2
    exit 1
fi
exec "$@" redis-server /data/redis.conf \
    --include "$runtime/redis_auth.conf" \
    --include "$runtime/suite-production.conf" \
    --aclfile "$runtime/redis_auth.acl"
