#!/bin/bash
# Unified performance test runner for all Robin/Postfix/Stalwart test suites.
# Auto-detects backend (Dovecot/Stalwart) and adjusts behavior accordingly.

set -e

COMPOSE_FILE=${COMPOSE_FILE:-docker-compose.robin.yaml}
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SUITE_DIR="$(pwd)"
JMETER_TEST="${SCRIPT_DIR}/performance-test.jmx"
RESULTS_DIR="${SUITE_DIR}/results"
BENCHMARK_USERS_CSV="${SCRIPT_DIR}/benchmark-users.csv"
BENCHMARK_WORKLOAD_CSV="${SCRIPT_DIR}/benchmark-workload.csv"
IMAP_TOOL="${SCRIPT_DIR}/../.scripts/imap-tool.py"
JMETER_RUN_DIR="${JMETER_RUN_DIR:-/tmp}"
TIMESTAMP=$(date +%Y%m%d-%H%M%S)
THREADS=${THREADS:-200}
LOOPS=${LOOPS:-1}
QUEUE_DRAIN_TIMEOUT_SECONDS=${QUEUE_DRAIN_TIMEOUT_SECONDS:-300}
MAILBOX_VERIFY_TIMEOUT_SECONDS=${MAILBOX_VERIFY_TIMEOUT_SECONDS:-60}

show_usage() {
    cat <<EOF
Usage: $0 [-t threads] [-l loops] [--full]
  -t threads   Number of concurrent threads (default: ${THREADS})
  -l loops     Emails per thread (default: ${LOOPS})
  --full       Shortcut for 200 threads x 50 loops (10,000 emails)

Environment overrides: THREADS, LOOPS, COMPOSE_FILE
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        -t|--threads) THREADS="$2"; shift 2 ;;
        -l|--loops) LOOPS="$2"; shift 2 ;;
        --full) THREADS=200; LOOPS=50; shift ;;
        -h|--help) show_usage; exit 0 ;;
        *) echo "Unknown option: $1"; show_usage; exit 1 ;;
    esac
done

TOTAL_EMAILS=$((THREADS * LOOPS))

# Colors for output.
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
NC='\033[0m' # No Color.

echo_info() {
    echo -e "${BLUE}[INFO]${NC} $1"
}

echo_success() {
    echo -e "${GREEN}[SUCCESS]${NC} $1"
}

echo_error() {
    echo -e "${RED}[ERROR]${NC} $1"
}

echo_warning() {
    echo -e "${YELLOW}[WARNING]${NC} $1"
}

resolve_compose_container_id() {
    docker-compose -f "$COMPOSE_FILE" ps -q "$1" 2>/dev/null | head -1
}

wait_for_local_port() {
    local port="$1"
    local timeout_seconds="$2"

    for _ in $(seq 1 "$timeout_seconds"); do
        if nc -z 127.0.0.1 "$port" >/dev/null 2>&1; then
            return 0
        fi
        sleep 1
    done

    return 1
}

wait_for_smtp_banner() {
    local port="$1"
    local timeout_seconds="${2:-45}"
    local consecutive_required="${3:-3}"
    local consecutive=0

    for _ in $(seq 1 "$timeout_seconds"); do
        if python3 - "$port" <<'PY' >/dev/null 2>&1
import socket
import sys

port = int(sys.argv[1])
sock = socket.create_connection(("127.0.0.1", port), timeout=1.0)
sock.settimeout(1.0)
banner = sock.recv(256)
sock.close()
if not banner.startswith(b"220"):
    raise SystemExit(1)
PY
        then
            consecutive=$((consecutive + 1))
            if [[ "$consecutive" -ge "$consecutive_required" ]]; then
                return 0
            fi
        else
            consecutive=0
        fi
        sleep 1
    done

    return 1
}

wait_for_stalwart_ready() {
    local smtp_port="${1:-}"
    local imap_port="${2:-}"
    local http_port="${3:-}"
    local timeout_seconds="${4:-45}"

    if [[ -n "$http_port" ]]; then
        if ! wait_for_local_port "$http_port" "$timeout_seconds"; then
            echo_error "Timed out waiting for Stalwart HTTP port ${http_port}"
            return 1
        fi
    fi

    if [[ -n "$imap_port" ]]; then
        if ! wait_for_local_port "$imap_port" "$timeout_seconds"; then
            echo_error "Timed out waiting for Stalwart IMAP port ${imap_port}"
            return 1
        fi
    fi

    if [[ -n "$smtp_port" ]]; then
        if ! wait_for_smtp_banner "$smtp_port" "$timeout_seconds" 5; then
            echo_error "Timed out waiting for Stalwart SMTP port ${smtp_port}"
            return 1
        fi
    fi

    # Stalwart can accept a shallow banner probe slightly before it is ready
    # to absorb the full JMeter connection burst, especially right after a
    # CLI-triggered reload.
    sleep 5

    return 0
}

csv_rows() {
    tail -n +2 "$1" | grep -v '^[[:space:]]*$'
}

sum_dovecot_mailboxes() {
    local container_id="$1"
    local total=0
    local status count

    while IFS=, read -r email _; do
        status="$(docker exec "$container_id" doveadm mailbox status -u "$email" messages INBOX 2>/dev/null || true)"
        count="$(printf '%s\n' "$status" | sed -n 's/.*messages=\([0-9][0-9]*\).*/\1/p' | tail -1)"
        if [[ -z "$count" ]]; then
            count=0
        fi
        total=$((total + count))
    done < <(csv_rows "$BENCHMARK_USERS_CSV")

    echo "$total"
}

sum_imap_mailboxes() {
    local total=0
    local output count

    while IFS=, read -r email password; do
        output="$(python3 "$IMAP_TOOL" --host 127.0.0.1 --port "${IMAP_PORT}" --user "$email" --pass "$password" --folder INBOX 2>/dev/null || true)"
        count="$(printf '%s\n' "$output" | sed -n 's/^Message count: \([0-9][0-9]*\)$/\1/p' | tail -1)"
        if [[ -z "$count" ]]; then
            count=0
        fi
        total=$((total + count))
    done < <(csv_rows "$BENCHMARK_USERS_CSV")

    echo "$total"
}

sum_local_storage_mailboxes() {
    local container_id="$1"
    local total

    # Robin's image has no shell, so count from a throwaway container that shares its volumes.
    total="$(csv_rows "$BENCHMARK_USERS_CSV" | cut -d, -f1 \
        | docker run --rm -i --network none --read-only --volumes-from "${container_id}:ro" "$STORAGE_COUNT_IMAGE" sh -c '
            total=0
            while read -r email; do
                count=$(find "$1/${email#*@}/${email%@*}/$2" -type f 2>/dev/null | wc -l)
                total=$((total + count))
            done
            echo "$total"' count "$LOCAL_STORAGE_ROOT" "$LOCAL_STORAGE_INBOUND_FOLDER" \
        | tr -d '[:space:]' || true)"

    echo "${total:-0}"
}

sum_rocksdb_storage_mailboxes() {
    local total=0
    local email username domain response count

    while IFS=, read -r email _; do
        username="${email%@*}"
        domain="${email#*@}"
        response="$(curl -s "http://127.0.0.1:${ROCKSDB_API_PORT}/store-rocksdb/${domain}/${username}/folders/${ROCKSDB_INBOX_FOLDER}/properties" || true)"
        count="$(python3 - "$response" <<'PY'
import json
import sys

try:
    payload = json.loads(sys.argv[1])
    print(int(payload.get("total", 0)))
except Exception:
    print(0)
PY
)"
        if [[ -z "$count" ]]; then
            count=0
        fi
        total=$((total + count))
    done < <(csv_rows "$BENCHMARK_USERS_CSV")

    echo "$total"
}

sum_mailboxes() {
    if [[ "$BACKEND" == "stalwart" ]]; then
        sum_imap_mailboxes
        return
    fi

    if [[ "$BACKEND" == "rocksdb-storage" ]]; then
        sum_rocksdb_storage_mailboxes
        return
    fi

    if [[ "$BACKEND" == "local-storage" ]]; then
        ROBIN_CONTAINER_ID="$(resolve_compose_container_id "${ROBIN_SERVICE}")"
        if [[ -z "$ROBIN_CONTAINER_ID" ]]; then
            echo_warning "Could not resolve Robin container for local mailbox counting"
            echo 0
            return
        fi
        sum_local_storage_mailboxes "$ROBIN_CONTAINER_ID"
        return
    fi

    DOVECOT_CONTAINER_ID="$(resolve_compose_container_id "${DOVECOT_SERVICE}")"
    if [[ -z "$DOVECOT_CONTAINER_ID" ]]; then
        echo_warning "Could not resolve Dovecot container for mailbox counting"
        echo 0
        return
    fi

    sum_dovecot_mailboxes "$DOVECOT_CONTAINER_ID"
}

get_robin_queue_size() {
    python3 - <<'PY'
import json
import urllib.request
try:
    data = json.load(urllib.request.urlopen('http://127.0.0.1:28080/health', timeout=2))
    print(data.get('queue', {}).get('size', -1))
except Exception:
    print(-1)
PY
}

resolve_queue_config_file() {
    if [[ "$COMPOSE_FILE" == *"queued"* ]]; then
        if [[ -f "${SUITE_DIR}/robin-cfg-queued/queue.json5" ]]; then
            printf '%s\n' "${SUITE_DIR}/robin-cfg-queued/queue.json5"
            return
        fi
        if [[ -f "${SUITE_DIR}/cfg-queued/queue.json5" ]]; then
            printf '%s\n' "${SUITE_DIR}/cfg-queued/queue.json5"
            return
        fi
    fi

    if [[ -f "${SUITE_DIR}/robin-cfg/queue.json5" ]]; then
        printf '%s\n' "${SUITE_DIR}/robin-cfg/queue.json5"
        return
    fi
    if [[ -f "${SUITE_DIR}/cfg/queue.json5" ]]; then
        printf '%s\n' "${SUITE_DIR}/cfg/queue.json5"
        return
    fi
    if [[ -f "${SUITE_DIR}/../.shared/robin/cfg/queue.json5" ]]; then
        printf '%s\n' "${SUITE_DIR}/../.shared/robin/cfg/queue.json5"
    fi
}

is_queue_enabled_for_suite() {
    local queue_config
    queue_config="$(resolve_queue_config_file)"
    if [[ -z "$queue_config" || ! -f "$queue_config" ]]; then
        return 0
    fi
    if grep -Eq '^[[:space:]]*enabled:[[:space:]]*false([[:space:]]|$)' "$queue_config"; then
        return 1
    fi
    return 0
}

uses_robin_queue_monitoring() {
    [[ "$CURRENT_DIR" == robin-* ]] || return 1
    is_queue_enabled_for_suite || return 1
    wait_for_local_port 28080 1 || return 1
    [[ "$(get_robin_queue_size)" != "-1" ]]
}

reset_queued_state() {
    if ! uses_robin_queue_monitoring; then
        return
    fi

    POSTGRES_CONTAINER_ID="$(resolve_compose_container_id "postgres")"
    if [[ -n "$POSTGRES_CONTAINER_ID" ]]; then
        docker exec "$POSTGRES_CONTAINER_ID" psql -U robin -d robin -c "truncate table relay_queue;" >/dev/null 2>&1 || true
        echo_info "Reset queued relay state"
    fi
}

wait_for_queue_drain() {
    [[ "$CURRENT_DIR" == robin-* ]] || return 0
    is_queue_enabled_for_suite || return 0

    if ! wait_for_local_port 28080 5; then
        echo_warning "Robin queue health endpoint did not become reachable"
        return 1
    fi

    local queue_size
    local saw_queue_probe=false

    if [[ "$(get_robin_queue_size)" == "-1" ]]; then
        echo_warning "Robin queue size probe unavailable, retrying during drain wait"
    fi

    echo_info "Waiting for Robin queue drain..."
    for _ in $(seq 1 "${QUEUE_DRAIN_TIMEOUT_SECONDS}"); do
        queue_size="$(get_robin_queue_size)"
        if [[ "$queue_size" == "-1" ]]; then
            sleep 1
            continue
        fi

        saw_queue_probe=true
        if [[ "$queue_size" == "0" ]]; then
            echo_success "Robin queue drained to zero"
            return 0
        fi
        sleep 1
    done

    if [[ "$saw_queue_probe" == false ]]; then
        echo_warning "Robin queue health endpoint never returned a queue size"
        return 1
    fi

    echo_warning "Robin queue did not drain within ${QUEUE_DRAIN_TIMEOUT_SECONDS}s"
    return 1
}

wait_for_expected_mailbox_count() {
    local expected_count="$1"
    local email_count

    for _ in $(seq 1 "${MAILBOX_VERIFY_TIMEOUT_SECONDS}"); do
        email_count="$(sum_mailboxes)"
        if [[ "$email_count" == "$expected_count" ]]; then
            printf '%s\n' "$email_count"
            return 0
        fi
        sleep 1
    done

    printf '%s\n' "$(sum_mailboxes)"
    return 1
}

# Auto-detect backend and test name from directory and compose file.
CURRENT_DIR="$(basename "$(pwd)")"
DOVECOT_SERVICE=""
STALWART_SERVICE=""
ROBIN_SERVICE="robin"
LOCAL_STORAGE_ROOT="/usr/local/robin/store/robin"
LOCAL_STORAGE_INBOUND_FOLDER="new"
STORAGE_COUNT_IMAGE="alpine:3.23"
ROCKSDB_API_PORT=28090
ROCKSDB_INBOX_FOLDER="Inbox"

# Check directory name first for more accurate detection.
if [[ "$CURRENT_DIR" == "robin-bare" ]]; then
    BACKEND="local-storage"
    TEST_NAME="robin-bare"
    USE_IMAP=false
elif [[ "$CURRENT_DIR" == "robin-bare-rocksdb" ]]; then
    BACKEND="rocksdb-storage"
    TEST_NAME="robin-bare-rocksdb"
    USE_IMAP=false
elif [[ "$CURRENT_DIR" == "robin-stalwart-direct" ]]; then
    BACKEND="stalwart"
    SMTP_PORT=2525
    IMAP_PORT=2143
    USE_IMAP=true
    STALWART_SERVICE="stalwart"
    TEST_NAME="robin-direct"
    STALWART_HTTP_PORT=28081
elif [[ "$CURRENT_DIR" == "robin-dovecot-lda" ]]; then
    BACKEND="dovecot"
    USE_IMAP=false
    if [[ "$COMPOSE_FILE" == *"postfix"* ]]; then
        TEST_NAME="postfix"
        DOVECOT_SERVICE="postfix-dovecot-lda"
    elif [[ "$COMPOSE_FILE" == *"haraka"* ]]; then
        TEST_NAME="haraka"
        DOVECOT_SERVICE="haraka-dovecot-lda"
    else
        TEST_NAME="robin"
        DOVECOT_SERVICE="robin-lda"
    fi
elif [[ "$CURRENT_DIR" == "robin-stalwart" ]]; then
    BACKEND="stalwart"
    SMTP_PORT=2525
    IMAP_PORT=2143
    USE_IMAP=true
    STALWART_SERVICE="stalwart"
    if [[ "$COMPOSE_FILE" == *"postfix"* ]]; then
        TEST_NAME="postfix"
        STALWART_HTTP_PORT=
    else
        TEST_NAME="robin"
        STALWART_HTTP_PORT=28081
    fi
elif [[ "$CURRENT_DIR" == "stalwart-bare" ]]; then
    BACKEND="stalwart"
    TEST_NAME="stalwart-bare"
    IMAP_PORT=2143
    SMTP_PORT=2525
    STALWART_HTTP_PORT=28082
    USE_IMAP=true
    STALWART_SERVICE="stalwart"
elif [[ "$COMPOSE_FILE" == *"stalwart"* ]]; then
    BACKEND="stalwart"
    TEST_NAME="stalwart"
    IMAP_PORT=2143
    USE_IMAP=true
    STALWART_SERVICE="stalwart"
elif [[ "$COMPOSE_FILE" == *"haraka"* ]]; then
    BACKEND="dovecot"
    TEST_NAME="haraka"
    DOVECOT_SERVICE="dovecot"
    USE_IMAP=false
elif [[ "$COMPOSE_FILE" == *"postfix"* ]]; then
    BACKEND="dovecot"
    TEST_NAME="postfix"
    DOVECOT_SERVICE="dovecot"
    USE_IMAP=false
else
    BACKEND="dovecot"
    TEST_NAME="robin"
    DOVECOT_SERVICE="dovecot"
    USE_IMAP=false
fi

# Check if JMeter is installed.
if ! command -v jmeter &> /dev/null; then
    echo_error "JMeter is not installed. Please install it first:"
    echo "  macOS:  brew install jmeter"
    echo "  Linux:  sudo apt-get install jmeter"
    echo "  Or download from: https://jmeter.apache.org/download_jmeter.cgi"
    exit 1
fi

echo_info "Compose file: ${COMPOSE_FILE}"
echo_info "Backend: ${BACKEND}"
echo

# Create results directory.
mkdir -p "$RESULTS_DIR"

if [[ ! -f "$BENCHMARK_USERS_CSV" || ! -f "$BENCHMARK_WORKLOAD_CSV" ]]; then
    echo_error "Benchmark workload files are missing"
    exit 1
fi

# Check if containers are already running.
if docker-compose -f "$COMPOSE_FILE" ps | grep -q "Up"; then
    echo_warning "Containers are already running. Using existing setup."
else
    echo_info "Starting Docker containers..."
    docker-compose -f "$COMPOSE_FILE" up -d

    echo_info "Waiting for services to become ready..."
    sleep 10

    if [[ "$BACKEND" == "stalwart" ]]; then
        wait_for_stalwart_ready "${SMTP_PORT:-}" "${IMAP_PORT:-}" "${STALWART_HTTP_PORT:-}" 45
    else
        sleep 20
    fi

    # Stalwart persists some limiter settings in its config DB, so force-disable
    # the active inbound IP and sender limiters after startup for perf suites.
    if [[ "$BACKEND" == "stalwart" ]]; then
        STALWART_CONTAINER_ID="$(resolve_compose_container_id "${STALWART_SERVICE}")"
        echo_info "Disabling Stalwart rate limiting via CLI..."
        if [[ -n "$STALWART_CONTAINER_ID" ]]; then
            docker exec "$STALWART_CONTAINER_ID" stalwart-cli -u http://localhost:8080 -c admin:benchmark \
                server add-config queue.limiter.inbound.ip.enable false 2>/dev/null || true
            docker exec "$STALWART_CONTAINER_ID" stalwart-cli -u http://localhost:8080 -c admin:benchmark \
                server add-config queue.limiter.inbound.sender.enable false 2>/dev/null || true
            docker exec "$STALWART_CONTAINER_ID" stalwart-cli -u http://localhost:8080 -c admin:benchmark \
                server reload-config 2>/dev/null || true
            echo_info "Rate limiting disabled"
            wait_for_stalwart_ready "${SMTP_PORT:-}" "${IMAP_PORT:-}" "${STALWART_HTTP_PORT:-}" 20
        else
            echo_warning "Could not resolve Stalwart container for rate limit configuration"
        fi
    fi
fi

# Verify containers are healthy.
echo_info "Checking container health..."
docker-compose -f "$COMPOSE_FILE" ps

# Keep mailbox state warm across the run series. Only queue state resets between queued Robin runs.
echo_info "Preparing sustained benchmark state for ${BACKEND}..."
reset_queued_state
BASELINE_EMAIL_COUNT=$(sum_mailboxes)
EXPECTED_EMAIL_COUNT=$((BASELINE_EMAIL_COUNT + TOTAL_EMAILS))
echo_info "Benchmark recipient pool baseline: ${BASELINE_EMAIL_COUNT} messages across $(csv_rows "$BENCHMARK_USERS_CSV" | wc -l) mailboxes"

# Run JMeter test.
echo_info "Starting JMeter performance test..."
echo_info "  Threads: ${THREADS}"
echo_info "  Emails per thread: ${LOOPS}"
echo_info "  Total emails: ${TOTAL_EMAILS}"
echo_info "  Workload CSV: ${BENCHMARK_WORKLOAD_CSV}"
echo_info "  Results: ${RESULTS_DIR}/${TEST_NAME}-${TIMESTAMP}"
echo_info "  JMeter log: ${RESULTS_DIR}/jmeter-${TIMESTAMP}.log"
echo

RESULTS_FILE="${RESULTS_DIR}/${TEST_NAME}-${TIMESTAMP}.jtl"
REPORT_DIR="${RESULTS_DIR}/${TEST_NAME}-${TIMESTAMP}-report"
JMETER_LOG="${RESULTS_DIR}/jmeter-${TIMESTAMP}.log"

(
    cd "$JMETER_RUN_DIR"
    jmeter -n -t "$JMETER_TEST" \
      -Jthreads="${THREADS}" \
      -Jloops="${LOOPS}" \
      -JworkloadCsv="${BENCHMARK_WORKLOAD_CSV}" \
      -l "$RESULTS_FILE" \
      -j "$JMETER_LOG" \
      -e -o "$REPORT_DIR"
)
JMETER_EXIT_CODE=$?

echo
echo

if [ $JMETER_EXIT_CODE -eq 0 ]; then
    echo_success "JMeter test completed successfully"
else
    echo_error "JMeter test failed with exit code: $JMETER_EXIT_CODE"
    exit $JMETER_EXIT_CODE
fi

# Count delivered emails.
wait_for_queue_drain || true

echo_info "Verifying email delivery..."
EMAIL_COUNT=$(wait_for_expected_mailbox_count "${EXPECTED_EMAIL_COUNT}") || true
DELIVERED_DELTA=$((EMAIL_COUNT - BASELINE_EMAIL_COUNT))
SUCCESS_COUNT=$(grep ",true," "$RESULTS_FILE" 2>/dev/null | wc -l)

echo_info "Messages in benchmark recipient pool: ${EMAIL_COUNT}"
echo_info "Messages added this run: ${DELIVERED_DELTA}/${TOTAL_EMAILS}"
echo_info "JMeter successful deliveries: ${SUCCESS_COUNT}/${TOTAL_EMAILS}"

if [ "$EMAIL_COUNT" -eq "${EXPECTED_EMAIL_COUNT}" ] 2>/dev/null; then
    echo_success "All ${TOTAL_EMAILS} emails were delivered to the benchmark recipient pool"
else
    echo_warning "Mailbox count mismatch: expected cumulative ${EXPECTED_EMAIL_COUNT}, got ${EMAIL_COUNT}"
fi

echo
echo_info "📊 Test Results Summary"
echo_info "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"
echo_info "  Backend:         ${BACKEND}"
echo_info "  Compose File:    ${COMPOSE_FILE}"
echo_info "  Total Emails:    ${TOTAL_EMAILS}"
echo_info "  Pool Baseline:   ${BASELINE_EMAIL_COUNT}"
echo_info "  Pool Delivered:  ${EMAIL_COUNT}"
echo_info "  Delta Delivered: ${DELIVERED_DELTA}"
echo_info "  MTA Accepted:    ${SUCCESS_COUNT}"
echo_info "  HTML Report:     ${REPORT_DIR}/index.html"
echo_info "  JMeter Log:      ${JMETER_LOG}"
echo_info "━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━"
echo

# Ask if user wants to stop containers.
read -p "Stop containers? [y/N] " -n 1 -r
echo
if [[ $REPLY =~ ^[Yy]$ ]]; then
    echo_info "Stopping containers..."
    docker-compose -f "$COMPOSE_FILE" down
    echo_success "Containers stopped"
else
    echo_info "Containers still running. Use 'docker-compose -f ${COMPOSE_FILE} down' to stop them."
fi
