#!/bin/bash
# The last script: the database is complete, so postgres-entrypoint.sh may start
# it from now on, and the copied passwords are no longer needed.
rm -f /dev/shm/suite-db-init/* /var/lib/postgresql/suite-init-unfinished
