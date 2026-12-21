#!/usr/bin/env bash
# Fails when any event was dead-lettered, or when the dead-letter topics cannot be read.
#
# Reads each dead-letter topic's end offsets rather than consuming it: a consumer that times out
# and a broker that cannot be reached both print nothing, and an empty count must mean "empty",
# never "could not look".
#
#   COMPOSE="docker compose -f platform/compose/compose.yaml" scripts/check-dead-letters.sh
set -euo pipefail

COMPOSE="${COMPOSE:-docker compose -f platform/compose/compose.yaml}"
TOPICS="${DLQ_TOPICS:-customer.events.dlq ledger.events.dlq payment.events.dlq}"

failed=0
for topic in $TOPICS; do
  # One "topic:partition:offset" line per partition; a missing topic or broker fails the call.
  # shellcheck disable=SC2086 # COMPOSE is a command line
  offsets=$($COMPOSE exec -T kafka /opt/kafka/bin/kafka-get-offsets.sh \
    --bootstrap-server kafka:9092 --command-config /tmp/admin.properties --topic "$topic" --time latest)
  if ! grep -Eq "^${topic//./\\.}:[0-9]+:[0-9]+$" <<<"$offsets"; then
    echo "could not read the end offsets of $topic:" >&2
    echo "$offsets" >&2
    exit 1
  fi
  count=$(awk -F: -v t="$topic" '$1 == t { n += $3 } END { print n + 0 }' <<<"$offsets")
  echo "$topic: $count"
  if [ "$count" -ne 0 ]; then
    echo "events were dead-lettered on $topic" >&2
    failed=1
  fi
done
exit "$failed"
