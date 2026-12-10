#!/usr/bin/env bash
# Writes .env from .env.example with a fresh random value for every empty secret.
# Refuses to overwrite an existing .env.
set -euo pipefail
cd "$(dirname "$0")/.."

if [[ -f .env ]]; then
  echo ".env already exists; delete it first to regenerate." >&2
  exit 1
fi

umask 077
while IFS= read -r line; do
  if [[ "$line" =~ ^([A-Z0-9_]+)=$ ]]; then
    printf '%s=%s\n' "${BASH_REMATCH[1]}" "$(openssl rand -hex 24)"
  else
    printf '%s\n' "$line"
  fi
done < .env.example > .env
echo "Wrote .env (mode 600)."
