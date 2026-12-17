#!/usr/bin/env bash
# One transfer is one trace: checks that Tempo holds a trace that runs from the gateway through
# the payment saga, the fraud check and the ledger, and on through the outbox and Kafka to both
# consumers (ADR 0013). A gap means a service stopped passing the trace context on.
#
#   scripts/check-traces.sh                  # uses the local otel-lgtm stack
#   TRACE_SERVICES="edge-gateway payment-service" scripts/check-traces.sh
set -euo pipefail

GRAFANA_URL="${GRAFANA_URL:-http://localhost:3000}"
TIMEOUT="${TRACE_TIMEOUT:-120}"
SERVICES="${TRACE_SERVICES:-edge-gateway payment-service fraud-service ledger-service notification-service insights-service}"
SEARCH="$GRAFANA_URL/api/datasources/proxy/uid/tempo/api/search"

query=""
for service in $SERVICES; do
  query="${query:+$query && }{ resource.service.name = \"$service\" }"
done
echo "looking for a trace with: $SERVICES"

deadline=$(( $(date +%s) + TIMEOUT ))
while :; do
  now=$(date +%s)
  found=$(curl -fsS --get "$SEARCH" \
    --data-urlencode "q=$query" --data-urlencode limit=1 \
    --data-urlencode start=$(( now - 6 * 3600 )) --data-urlencode end="$now" |
    jq -r '.traces[0].traceID // empty')
  if [ -n "$found" ]; then
    echo "trace $found crosses every service; open it in Grafana: $GRAFANA_URL/explore (Tempo, trace id $found)"
    exit 0
  fi
  if [ "$now" -ge "$deadline" ]; then
    echo "no trace crossed every service within ${TIMEOUT}s" >&2
    exit 1
  fi
  sleep 5
done
