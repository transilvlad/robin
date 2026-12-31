#!/bin/sh
# Starts Garage as a single node and, until it is done once, gives the node its
# role and creates the bucket and the key Robin stores mail with. Every step
# checks first, so a restart changes nothing and an interrupted first start is
# finished by the next one.
set -eu
umask 077

secret() {
    # A file of another user cannot be read here either: this container has no capabilities.
    if [ ! -f "/run/secrets/$1" ] || [ ! -r "/run/secrets/$1" ] || [ ! -s "/run/secrets/$1" ]; then
        echo "ERROR: secrets/$1 is missing, empty or not readable by root; run sudo bash .suite/init-secrets.sh" >&2
        exit 1
    fi
    tr -d '\r\n' < "/run/secrets/$1"
}

rpc_secret="$(secret garage_rpc_secret)"
access_key="$(secret s3_access_key)"
secret_key="$(secret s3_secret_key)"
bucket="${S3_BUCKET:-robin-mail}"

case "$access_key" in
    GK????????????????????????) ;;
    *) echo "ERROR: secrets/s3_access_key must be GK followed by 24 hexadecimal characters" >&2; exit 1 ;;
esac
if [ "${#secret_key}" -ne 64 ] || [ "${#rpc_secret}" -ne 64 ]; then
    echo "ERROR: secrets/s3_secret_key and secrets/garage_rpc_secret must each be 64 hexadecimal characters" >&2
    exit 1
fi

mkdir -p /var/lib/garage/meta /var/lib/garage/data 2>/dev/null || true
if ! : 2>/dev/null > /var/lib/garage/meta/.writable || ! : 2>/dev/null > /var/lib/garage/data/.writable; then
    echo "ERROR: the store cannot write to its folder; S3_DATA_DIR must belong to root" >&2
    exit 1
fi
rm -f /var/lib/garage/meta/.writable /var/lib/garage/data/.writable

# Written to memory on every start: the RPC secret is not kept in the image or on the data volume.
rm -f /run/garage/ready
cat > "$GARAGE_CONFIG_FILE" <<CONFIG
metadata_dir = "/var/lib/garage/meta"
data_dir = "/var/lib/garage/data"
db_engine = "sqlite"
metadata_fsync = true
data_fsync = true
replication_factor = 1
rpc_bind_addr = "127.0.0.1:3901"
rpc_public_addr = "127.0.0.1:3901"
rpc_secret = "$rpc_secret"

[s3_api]
s3_region = "garage"
api_bind_addr = "0.0.0.0:3900"
root_domain = ".s3.garage"
CONFIG

garage server &
server=$!
trap 'kill -TERM "$server" 2>/dev/null; wait "$server" || true; exit 0' TERM INT

attempts=0
until garage status > /dev/null 2>&1; do
    attempts=$((attempts + 1))
    if ! kill -0 "$server" 2>/dev/null; then
        echo "ERROR: Garage stopped while starting" >&2
        exit 1
    fi
    if [ "$attempts" -ge 60 ]; then
        echo "ERROR: Garage did not answer within 60 seconds" >&2
        exit 1
    fi
    sleep 1
done

if garage layout show 2>/dev/null | grep -q 'layout version: 0$'; then
    node="$(garage node id -q 2>/dev/null | cut -c1-16)"
    garage layout assign -z suite -c "${S3_STORE_CAPACITY:-100G}" "$node" > /dev/null
    garage layout apply --version 1 > /dev/null
    echo "Garage: gave this node its role"
fi
if ! garage bucket info "$bucket" > /dev/null 2>&1; then
    garage bucket create "$bucket" > /dev/null
    echo "Garage: created bucket $bucket"
fi
if ! garage key info "$access_key" > /dev/null 2>&1; then
    garage key import --yes -n robin "$access_key" "$secret_key" > /dev/null
    echo "Garage: imported Robin's key"
fi
# Robin only writes. Reading the copies takes a key of your own (suite-operations.md).
garage bucket allow --write "$bucket" --key "$access_key" > /dev/null

: > /run/garage/ready
echo "Garage: ready, bucket $bucket"
wait "$server"
