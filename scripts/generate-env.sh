#!/usr/bin/env bash
# Writes .env from .env.example with a fresh random value for every empty secret.
# If .env already exists, only secrets that are missing from it are added; existing values are
# never changed, so data volumes created with them keep working.
set -euo pipefail
cd "$(dirname "$0")/.."

umask 077
if [[ ! -f .env ]]; then
  while IFS= read -r line; do
    if [[ "$line" =~ ^([A-Z0-9_]+)=$ ]]; then
      printf '%s=%s\n' "${BASH_REMATCH[1]}" "$(openssl rand -hex 24)"
    else
      printf '%s\n' "$line"
    fi
  done < .env.example > .env
  echo "Wrote .env (mode 600)."
  exit 0
fi

added=0
while IFS= read -r line; do
  if [[ "$line" =~ ^([A-Z0-9_]+)=$ ]] && ! grep -q "^${BASH_REMATCH[1]}=" .env; then
    printf '%s=%s\n' "${BASH_REMATCH[1]}" "$(openssl rand -hex 24)" >> .env
    echo "Added ${BASH_REMATCH[1]} to .env."
    added=$((added + 1))
  fi
done < .env.example
[[ "$added" -gt 0 ]] || echo ".env already has every secret; nothing changed."
