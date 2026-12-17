#!/usr/bin/env bash
# Runs one of the k6 scripts in tests/perf against the local stack (make up-all first).
#
# Uses k6 from PATH when it is installed, otherwise the pinned grafana/k6 image. Secrets come
# from .env; the summary lands in tests/perf/results/<script>.json.
#
#   scripts/k6.sh fraud.js                    # PROFILE=ci by default
#   PROFILE=smoke scripts/k6.sh transfers.js
#   K6_ARGS="--no-thresholds" scripts/k6.sh transfers.js
set -euo pipefail
cd "$(dirname "$0")/../tests/perf"

script="${1:?usage: scripts/k6.sh <script.js>}"
[ -f "$script" ] || { echo "no such script: tests/perf/$script" >&2; exit 2; }

set -a
# shellcheck disable=SC1091
[ -f ../../.env ] && . ../../.env
set +a
export PROFILE="${PROFILE:-ci}" K6_NO_USAGE_REPORT=true
mkdir -p results
summary="results/${script%.js}-${PROFILE}.json"
# shellcheck disable=SC2206
extra=(${K6_ARGS:-})

if command -v k6 >/dev/null 2>&1; then
  exec k6 run --summary-export "$summary" "${extra[@]}" "$script"
fi

image="${K6_IMAGE:-grafana/k6:1.8.3}"
exec docker run --rm -i --network host --user "$(id -u):$(id -g)" \
  -e PROFILE -e K6_NO_USAGE_REPORT -e GATEWAY_URL -e KEYCLOAK_URL -e FRAUD_GRPC -e KEYCLOAK_ADMIN_PASSWORD \
  -v "$(cd ../.. && pwd):/work" -w /work/tests/perf \
  "$image" run --summary-export "$summary" "${extra[@]}" "$script"
