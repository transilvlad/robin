#!/bin/bash
# Initialize directory structure and file permissions for Robin full suite.
# Run after cloning: sudo bash .suite/init-suite.sh --demo|--production

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODE="${1:-}"
if [ "$#" -ne 1 ] || { [ "$MODE" != "--demo" ] && [ "$MODE" != "--production" ]; }; then
    echo "Usage: $0 --demo|--production" >&2
    echo "Existing deployments must use the explicit migration/preflight procedure, not initialization." >&2
    exit 2
fi
if [ "$MODE" = "--production" ]; then
    existing_volume="$(docker volume ls --quiet --filter 'name=^suite-postgres-data$')" || {
        echo "ERROR: Cannot inspect existing PostgreSQL state." >&2
        exit 1
    }
    if [ -n "$existing_volume" ]; then
        echo "ERROR: PostgreSQL state already exists. Initialization is not a production migration." >&2
        exit 1
    fi
fi

echo "Initializing .suite infrastructure..."
echo ""

# Create log directories
echo "Creating log directories..."
mkdir -p "$SCRIPT_DIR/../log/"{postgres,postgres-standby,clamav,clamav-2,rspamd,rspamd-2,robin,dovecot,cyrus,imap-proxy,roundcube}

# Create store directories
echo "Creating store directories..."
mkdir -p "$SCRIPT_DIR/../store/"{robin,dovecot}

# Robin Admin's Compose file, which the suite includes, declares the suite's
# network external, and Compose never creates an external network.
docker network inspect suite >/dev/null 2>&1 || docker network create suite >/dev/null

# Generate a self-signed IMAP TLS certificate for the demo baseline, used by
# Dovecot or by the Cyrus backend's IMAP proxy.
# Production should mount operator-issued material via docker-compose.production.yaml.
CERT_DIR="$SCRIPT_DIR/etc/dovecot/certs"
if [ "$MODE" = "--demo" ] && { [ ! -f "$CERT_DIR/imap.crt" ] || [ ! -f "$CERT_DIR/imap.key" ]; }; then
    echo "Generating self-signed IMAP certificate..."
    mkdir -p "$CERT_DIR"
    openssl req -x509 -newkey rsa:2048 -days 3650 -nodes \
      -subj "/CN=imap-backend" \
      -keyout "$CERT_DIR/imap.key" -out "$CERT_DIR/imap.crt" 2>/dev/null
    chmod 600 "$CERT_DIR/imap.key"
fi

echo ""
echo "Setting file permissions..."
chown 5000:5000 "$SCRIPT_DIR/../store/dovecot"
chmod 750 "$SCRIPT_DIR/../store/dovecot"
echo "  - Dovecot mailbox root owned by 5000:5000"
# Rspamd's image never runs as root, so it cannot take over the folder itself.
chown 11333:11333 "$SCRIPT_DIR/../log/rspamd" "$SCRIPT_DIR/../log/rspamd-2"
echo "  - Rspamd log folders owned by 11333:11333"

echo ""
echo "✓ Initialization complete"
echo ""
echo "Directory structure created:"
tree -L 1 "$SCRIPT_DIR/../log" "$SCRIPT_DIR/../store" 2>/dev/null || (ls -la "$SCRIPT_DIR/../log/" && ls -la "$SCRIPT_DIR/../store/")

echo ""
echo "You can now run the full suite, from the .suite folder:"
echo "  Configure .suite/.env and run sudo bash .suite/init-secrets.sh first."
echo "  cd .suite"
echo "  docker compose up -d --build"
echo "  For production, also set MAIL_HOSTNAME and MAIL_TLS_DIR and include docker-compose.production.yaml."
echo "  Demo listeners default to loopback; explicitly choose MAIL_BIND only after reviewing exposure."
echo ""
echo "Or run the integration tests, from the checkout root:"
echo "  docker compose --project-directory .integration --profile test run --rm integration-tests"
