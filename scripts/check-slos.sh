#!/usr/bin/env bash
# Phase 5 exit gate: every SLO was met while the performance suite ran (docs/slos.md).
#
# Reads the SLO recording rules from Prometheus, through Grafana in the local otel-lgtm stack,
# and fails when an SLO spent more than its whole error budget over the window, or saw no
# traffic at all (a gate that measured nothing must not pass).
#
#   scripts/check-slos.sh                    # last 30 minutes, every SLO
#   PROFILE=full scripts/check-slos.sh       # last 2 hours: the full suite runs for about an hour
#   SLO_WINDOW=1h scripts/check-slos.sh      # one of the recorded windows: 5m 30m 1h 2h 6h 1d 3d 30d
#   SLOS="fraud-latency" scripts/check-slos.sh
set -euo pipefail

GRAFANA_URL="${GRAFANA_URL:-http://localhost:3000}"
# The full profile runs fraud, transfers and sessions one after another for about 55 minutes, so a
# 30 minute window would judge only the session run and miss every transfer.
if [ "${PROFILE:-ci}" = full ]; then default_window=2h; else default_window=30m; fi
WINDOW="${SLO_WINDOW:-$default_window}"
SLOS="${SLOS:-api-availability api-latency transfer-latency fraud-latency}"
PROM="$GRAFANA_URL/api/datasources/proxy/uid/prometheus/api/v1/query"

query() {
  curl -fsS --get "$PROM" --data-urlencode "query=$1" |
    jq -r '.data.result[] | "\(.metric.slo) \(.value[1])"'
}

# Recording rules run every 30 seconds; give the last one time to cover the end of the run.
sleep "${SLO_SETTLE_SECONDS:-45}"

declare -A errors objectives
while read -r slo value; do errors[$slo]=$value; done < <(query "slo:sli_error:ratio_rate$WINDOW")
while read -r slo value; do objectives[$slo]=$value; done < <(query 'slo:objective:ratio')

failed=0
printf '%-18s %-10s %-12s %-12s %s\n' SLO OBJECTIVE ERRORS BUDGET RESULT
for slo in $SLOS; do
  objective="${objectives[$slo]:-}"
  error="${errors[$slo]:-}"
  if [ -z "$objective" ]; then
    printf '%-18s %s\n' "$slo" "no objective recorded: are the SLO rules loaded?"
    failed=1
    continue
  fi
  if [ -z "$error" ] || [ "$error" = "NaN" ]; then
    printf '%-18s %-10s %s\n' "$slo" "$objective" "no traffic in the last $WINDOW"
    failed=1
    continue
  fi
  result=$(awk -v e="$error" -v o="$objective" 'BEGIN {
    budget = 1 - o
    printf "%-12.6f %-12.6f %s", e, budget, (e <= budget ? "met" : "MISSED")
  }')
  printf '%-18s %-10s %s\n' "$slo" "$objective" "$result"
  case "$result" in *MISSED) failed=1 ;; esac
done

if [ "$failed" -ne 0 ]; then
  echo "SLO gate failed over the last $WINDOW" >&2
  exit 1
fi
echo "every SLO met over the last $WINDOW"
