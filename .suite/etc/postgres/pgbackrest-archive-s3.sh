#!/bin/sh
# Started as postgres in the background by the primary's entrypoint with
# docker-compose.postgres-s3.yaml, and started again whenever it stops: pushes
# the WAL that pgbackrest-archive-push.sh queued to the S3 repository, oldest
# first, and removes each once it is stored there. Its own queue limit is
# POSTGRES_S3_QUEUE_MAX, applied by pgbackrest-archive-push.sh.
# While S3 cannot be reached, the queue waits and grows, and every few minutes
# the error is reported.
set -u
. /etc/postgresql/suite-lib.sh

queue=/var/lib/postgresql/pgbackrest-s3-queue
failures=0
while :; do
    for name in $(ls "$queue" 2>/dev/null | sort); do
        if output="$(pgbackrest_repo 2 archive-push "$queue/$name" 2>&1)"; then
            rm -f "$queue/$name"
            if [ "$failures" -gt 0 ]; then
                echo "S3 repository reachable again; pushing the queued WAL"
                failures=0
            fi
        else
            if [ $((failures % 5)) -eq 0 ]; then
                echo "WARNING: Cannot push $name to the S3 repository; $(ls "$queue" | wc -l) WAL files wait in $queue: $output" >&2
            fi
            failures=$((failures + 1))
            break
        fi
    done
    sleep 5
done
