#!/usr/bin/env bash
# DAST: OWASP ZAP against the running stack, as a signed-in customer (docs/security/dast.md).
#
#   1. signs a scanner customer in through Keycloak (a Playwright helper) and keeps the cookie
#   2. baseline (passive) scan of the web app on :5173
#   3. API scan from the OpenAPI contract, through the same nginx, with the session and the
#      CSRF token on every request, and ZAP's active rules attacking each operation
#   4. fails on any High risk alert, or on any rule platform/security/zap/rules.tsv marks FAIL
#
# Reports land in dast-reports/. Start the stack first (make up-all); the gateway's per-customer
# rate limit must be raised for the scan (RATE_LIMIT_PER_MINUTE in .env, see the DAST workflow).
#
#   scripts/dast.sh
#   ZAP_MAX_MINUTES=5 scripts/dast.sh
set -euo pipefail
cd "$(dirname "$0")/.."

ZAP_IMAGE="${ZAP_IMAGE:-zaproxy/zap-stable:2.16.1}"
TARGET="${DAST_TARGET:-http://localhost:5173}"
MAX_MINUTES="${ZAP_MAX_MINUTES:-15}"
OUT=dast-reports

mkdir -p "$OUT"
# ZAP runs as its own user inside the container and writes its reports here.
chmod 0777 "$OUT"

session_file="$(mktemp)"
trap 'rm -f "$session_file"' EXIT
(
  cd tests/e2e
  set -a
  # shellcheck disable=SC1091
  . ../../.env
  set +a
  SCANNER_SESSION_FILE="$session_file" pnpm exec playwright test tests/scanner-session.spec.ts --reporter=line
)
cookie="$(jq -r .cookie "$session_file")"
csrf="$(jq -r .csrfToken "$session_file")"

signed_in() {
  [ "$(curl -s -o /dev/null -w '%{http_code}' -H "Cookie: $cookie" "$TARGET/v1/me")" = 200 ]
}
signed_in || { echo "the scanner session does not reach the API" >&2; exit 1; }

# Every request carries the session and the CSRF token. The sign-in and sign-out endpoints are
# left out: signing out would end the scan's session, and sign-in is rate limited by address.
zap_options=(
  -config "replacer.full_list(0).description=session"
  -config "replacer.full_list(0).enabled=true"
  -config "replacer.full_list(0).matchtype=REQ_HEADER"
  -config "replacer.full_list(0).matchstr=Cookie"
  -config "replacer.full_list(0).regex=false"
  -config "replacer.full_list(0).replacement=$cookie"
  -config "replacer.full_list(1).description=csrf"
  -config "replacer.full_list(1).enabled=true"
  -config "replacer.full_list(1).matchtype=REQ_HEADER"
  -config "replacer.full_list(1).matchstr=X-CSRF-Token"
  -config "replacer.full_list(1).regex=false"
  -config "replacer.full_list(1).replacement=$csrf"
  -config "globalexcludeurl.url_list.url(0).regex=^https?://[^/]+/auth/(login|logout|callback).*$"
  -config "globalexcludeurl.url_list.url(0).enabled=true"
  -config "globalexcludeurl.url_list.url(0).description=sign-in and sign-out"
  -config "globalexcludeurl.url_list.url(1).regex=^https?://[^/]+/v1/notifications/stream.*$"
  -config "globalexcludeurl.url_list.url(1).enabled=true"
  -config "globalexcludeurl.url_list.url(1).description=push stream: one response lasts minutes"
  -config "scanner.maxScanDurationInMins=$MAX_MINUTES"
  -config "scanner.maxRuleDurationInMins=3"
)

# The OpenAPI import sends one request to every operation before the active scan starts, and
# ZAP's URL exclusions do not apply to that import. So the scanner gets a copy of the contract
# without the sign-in, callback and sign-out operations: a POST to /auth/logout during the import
# would end the scan's session, and everything after it would only attack the sign-in wall. The
# push stream is left out too: each response stays open for minutes and would stall the scanner.
# Its authentication is the same session check as every /v1 path (security.spec.ts).
awk '
  /^  \/auth\/(login|callback|logout):/ { skip = 1; next }
  /^  \/v1\/notifications\/stream:/ { skip = 1; next }
  skip && (/^  \// || /^[^ #]/) { skip = 0 }
  !skip
' contracts/openapi/public-api.v1.yaml >"$OUT/api.yaml"
if grep -qE '^  /(auth/(login|callback|logout)|v1/notifications/stream):' "$OUT/api.yaml" || ! grep -q '^  /v1/transfers:' "$OUT/api.yaml"; then
  echo "could not prepare the scanner's copy of the API contract" >&2
  exit 1
fi
cp platform/security/zap/rules.tsv "$OUT/rules.tsv"

# ZAP sees only the reports folder, which holds its inputs and is writable by its own user.
zap() {
  docker run --rm --network host -v "$PWD/$OUT:/zap/wrk:rw" "$ZAP_IMAGE" "$@"
}

status=0
echo "baseline scan of $TARGET"
zap zap-baseline.py -t "$TARGET" -c rules.tsv -I \
  -J baseline.json -r baseline.html -w baseline.md || status=$?
[ "$status" -le 2 ] || { echo "baseline scan did not run (exit $status)" >&2; exit "$status"; }

echo "API scan of $TARGET from contracts/openapi/public-api.v1.yaml, without the sign-in operations"
status=0
zap zap-api-scan.py -t api.yaml -f openapi -O "$TARGET" \
  -c rules.tsv -I \
  -J api.json -r api.html -w api.md \
  -z "${zap_options[*]@Q}" || status=$?
[ "$status" -le 2 ] || { echo "API scan did not run (exit $status)" >&2; exit "$status"; }

# A scan that lost its session part way through only attacked the sign-in wall.
signed_in || { echo "the scanner session ended during the scan; the results do not cover the API" >&2; exit 1; }

# -I keeps ZAP from failing on warnings; the gate is here: any High risk alert, and any alert
# from a rule that rules.tsv marks FAIL, fails the build.
failed=0
for report in "$OUT/baseline.json" "$OUT/api.json"; do
  jq -r '.site[]?.alerts[]? | "\(.riskcode)\t\(.pluginid)\t\(.alert)\t\(.count)"' "$report" |
    sort -r | uniq | while IFS=$'\t' read -r risk id name count; do
      printf '%s  risk=%s  [%s] %s (%s)\n' "$(basename "$report")" "$risk" "$id" "$name" "$count"
    done
  high=$(jq '[.site[]?.alerts[]? | select((.riskcode | tonumber) >= 3)] | length' "$report")
  fail_rules=$(awk -F'\t' '$2 == "FAIL" { print $1 }' platform/security/zap/rules.tsv | paste -sd, -)
  failing=$(jq --arg ids "$fail_rules" \
    '[.site[]?.alerts[]? | select(.pluginid as $p | ($ids | split(",")) | index($p))] | length' "$report")
  if [ "$high" -gt 0 ] || [ "$failing" -gt 0 ]; then
    echo "$(basename "$report"): $high high risk alert(s), $failing alert(s) from rules marked FAIL" >&2
    failed=1
  fi
done
[ "$failed" -eq 0 ] || exit 1
echo "DAST passed: no high risk findings"
