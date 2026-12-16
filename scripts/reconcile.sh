#!/usr/bin/env bash
# Phase 4 exit gate: the read side (insights_db) matches the ledger (ledger_db).
#
# For every account, compares the booked balance and the money held for transfers in flight.
# The read side is eventually consistent, so the check polls until both agree or the timeout
# passes, then prints the accounts that differ and fails.
#
#   scripts/reconcile.sh            # uses the local compose platform
#   RECONCILE_TIMEOUT=120 scripts/reconcile.sh
set -euo pipefail
cd "$(dirname "$0")/.."

TIMEOUT="${RECONCILE_TIMEOUT:-90}"
COMPOSE=(docker compose --env-file .env -f platform/compose/compose.yaml)

query() {
  "${COMPOSE[@]}" exec -T postgres psql -U postgres -d "$1" -v ON_ERROR_STOP=1 -AtX -c "$2"
}

# account id | booked balance | held for transfers in flight
LEDGER_SQL="
SELECT a.id,
       COALESCE((SELECT SUM(CASE p.direction WHEN 'CREDIT' THEN p.amount ELSE -p.amount END)
                 FROM journal_postings p WHERE p.account_id = a.id), 0)::numeric(19,4),
       COALESCE((SELECT SUM(r.amount) FROM reservations r
                 WHERE r.account_id = a.id AND r.status = 'ACTIVE'), 0)::numeric(19,4)
FROM accounts a ORDER BY a.id"

INSIGHTS_SQL="
WITH ids AS (SELECT account_id FROM accounts
             UNION SELECT account_id FROM entries
             UNION SELECT account_id FROM holds)
SELECT i.account_id,
       COALESCE((SELECT SUM(CASE e.direction WHEN 'IN' THEN e.amount ELSE -e.amount END)
                 FROM entries e WHERE e.account_id = i.account_id), 0)::numeric(19,4),
       COALESCE((SELECT SUM(h.amount) FROM holds h
                 WHERE h.account_id = i.account_id AND h.state = 'ACTIVE'), 0)::numeric(19,4)
FROM ids i ORDER BY i.account_id"

ledger_file="$(mktemp)"
insights_file="$(mktemp)"
trap 'rm -f "$ledger_file" "$insights_file"' EXIT

deadline=$((SECONDS + TIMEOUT))
while true; do
  query ledger_db "$LEDGER_SQL" > "$ledger_file"
  query insights_db "$INSIGHTS_SQL" > "$insights_file" 2>/dev/null || : > "$insights_file"
  if diff -q "$ledger_file" "$insights_file" > /dev/null; then
    accounts=$(wc -l < "$ledger_file" | tr -d ' ')
    echo "Projections match the ledger: $accounts accounts, booked balances and holds agree."
    exit 0
  fi
  if (( SECONDS >= deadline )); then
    echo "Projections do not match the ledger after ${TIMEOUT}s (< ledger, > insights):" >&2
    diff "$ledger_file" "$insights_file" >&2 || true
    exit 1
  fi
  sleep 3
done
