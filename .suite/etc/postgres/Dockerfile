# PostgreSQL with pgBackRest, for docker-compose.postgres-replica.yaml.
# Built on the reviewed PostgreSQL image; pgBackRest comes from the same
# signed PostgreSQL apt repository the image already uses; the CA bundle lets it
# trust an S3 endpoint with a public certificate.
ARG POSTGRES_IMAGE=postgres:18
FROM ${POSTGRES_IMAGE}

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates pgbackrest \
    && rm -rf /var/lib/apt/lists/*

# One stanza, "robin", in /var/lib/pgbackrest. Keeps two full backups and the
# WAL needed to restore to any point since the older one.
ENV PGBACKREST_STANZA=robin \
    PGBACKREST_PG1_PATH=$PGDATA \
    PGBACKREST_REPO1_PATH=/var/lib/pgbackrest \
    PGBACKREST_REPO1_RETENTION_FULL=2 \
    PGBACKREST_COMPRESS_TYPE=zst \
    PGBACKREST_START_FAST=y \
    PGBACKREST_LOCK_PATH=/tmp/pgbackrest \
    PGBACKREST_LOG_LEVEL_FILE=off
