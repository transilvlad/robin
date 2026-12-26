#!/bin/sh
# PostgreSQL's archive_command with docker-compose.postgres-replica.yaml:
# pgbackrest-archive-push.sh %p. WAL goes to the local repository (repo1) here;
# only its failure makes PostgreSQL retry the segment. With
# docker-compose.postgres-s3.yaml the segment is then queued on the data volume
# for pgbackrest-archive-s3.sh, which pushes it to the S3 repository (repo2) in
# the background, so an S3 outage never holds back or gaps the local archive.
# pgBackRest itself pushes to every repository in turn and, while one cannot be
# reached, advances the others by about a segment per connection timeout
# (pgbackrest.org/user-guide.html#multi-repo).
set -eu
. /etc/postgresql/suite-lib.sh

wal="$1"
gap=/var/lib/postgresql/pgbackrest-archive-gap

# Once more WAL waits than PGBACKREST_ARCHIVE_PUSH_QUEUE_MAX, pgBackRest drops it
# and reports success, so PostgreSQL counts no failure. This keeps a file that
# says since when, until an operator removes it after a new full backup.
push() {
    status=0
    output="$("$@" 2>&1)" || status=$?
    [ -z "$output" ] || printf '%s\n' "$output" >&2
    case "$output" in
        *"dropped WAL file"*)
            # A full data volume can leave the file empty; the next drop then says
            # that it was not the first.
            if [ ! -s "$gap" ]; then
                first="was the first WAL segment left out of the archive"
                [ ! -e "$gap" ] || first="was left out of the archive, and at least one WAL segment before it"
                echo "$(date -u +%Y-%m-%dT%H:%M:%SZ) ${wal##*/} $first" > "$gap" || true
            fi
            echo "WARNING: The WAL archive has a gap that point-in-time recovery cannot cross ($gap)" >&2
            ;;
    esac
    return "$status"
}

if [ -z "${PGBACKREST_REPO2_TYPE:-}" ]; then
    push pgbackrest archive-push "$wal"
    exit 0
fi
push pgbackrest_repo 1 archive-push "$wal"

# The segment is safe locally: nothing from here on fails archive_command, which
# would keep it in pg_wal. A full queue, or one it cannot be copied to, leaves
# it out of the S3 copy only; a fatal shell error ends only the subshell.
set +e
queue=/var/lib/postgresql/pgbackrest-s3-queue
name="$(basename "$wal")"
(
    max="${POSTGRES_S3_QUEUE_MAX:-4GB}"
    # The entrypoint warns about an unreadable limit once, at start.
    limit="$(size_kb "$max")" || { max=4GB; limit="$(size_kb "$max")"; }
    if [ "$(du -sk "$queue" | cut -f1)" -ge "$limit" ]; then
        echo "WARNING: dropped $name from the S3 copy: its queue in $queue holds $max" >&2
        exit 0
    fi
    cp "$wal" "$queue/.$name" && mv "$queue/.$name" "$queue/$name"
) || {
    rm -f "$queue/.$name"
    echo "WARNING: dropped $name from the S3 copy: it could not be queued in $queue" >&2
}
exit 0
