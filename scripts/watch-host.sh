#!/usr/bin/env bash
# Prints the machine's memory and load, and the containers using the most memory, every 30
# seconds until it is stopped. Run it beside a load test: when the machine itself dies, the log
# printed so far is the only evidence left.
#
#   scripts/watch-host.sh &        # WATCH_SECONDS=10 for a closer look
set -uo pipefail

while true; do
  free -m | awk '
    /^Mem:/  { printf "[host] memory %d of %d MB used, %d MB available", $3, $2, $7 }
    /^Swap:/ { printf ", swap %d of %d MB", $3, $2 }'
  printf ', load %s\n' "$(cut -d' ' -f1-3 /proc/loadavg)"
  docker stats --no-stream --format '{{.MemPerc}} {{.CPUPerc}} {{.Name}} {{.MemUsage}}' 2>/dev/null |
    awk '{ print $4, "cpu", $2, $3 }' | sort -rh | head -8 | sed 's/^/[host]   /'
  sleep "${WATCH_SECONDS:-30}"
done
