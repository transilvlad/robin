#!/bin/sh
# Start ClamAV on current signatures.
#
# The image starts freshclam and clamd together. On a first start, or one after
# a long stop, clamd reads the old signatures while freshclam replaces them.
# freshclam tells clamd of an update over a socket that is not there yet, and
# clamd compares later checks with the files as they were once it had loaded, so
# it scans with the old signatures until the next update is published.
set -eu

# A clamd option runs clamd alone, on signatures another container updates.
if [ "$#" -eq 0 ]; then
    # No clamd to notify of the update yet. A freshclam that is not a daemon opens
    # its log file as the clamav user, which cannot create one in a new log folder.
    sed -e 's|^\(NotifyClamd \)|#\1|' -e 's|^\(UpdateLogFile \)|#\1|' \
        /etc/clamav/freshclam.conf > /tmp/freshclam_start.conf
    # An unreachable mirror must not keep the scanner from starting: the image's
    # freshclam goes on trying, and signature age is monitored.
    timeout 120 freshclam --foreground --stdout --config-file=/tmp/freshclam_start.conf ||
        echo "WARNING: No signature update before start; clamd loads the signatures it has" >&2
    rm -f /tmp/freshclam_start.conf
fi

exec /init "$@"
