#!/bin/sh
# Runs the local Vault and keeps it unsealed (Docker Compose only).
#
# On the first start it initialises Vault with a single unseal key, which it keeps in the data
# volume so later starts can unseal without anyone typing it, and swaps the one-time root token
# for an admin token whose id is VAULT_ADMIN_TOKEN (from make env), so vault-init and operators
# keep using the same token. Keeping the unseal key next to the data defeats the seal: that is
# acceptable only here, where the alternative (-dev) keeps nothing at all. Production runs Vault
# with auto-unseal from a cloud KMS and never stores a key like this.
set -eu

: "${VAULT_ADMIN_TOKEN:?run make env}"
export VAULT_ADDR=http://127.0.0.1:8200
UNSEAL_KEY_FILE=/vault/file/.local-unseal-key

vault server -config=/vault/config/vault.hcl &
server=$!
trap 'kill -TERM "$server" 2>/dev/null; wait "$server"' TERM INT

# vault status: 0 = unsealed, 2 = sealed or not initialised, 1 = not answering yet.
while :; do
  rc=0
  vault status >/dev/null 2>&1 || rc=$?
  [ "$rc" -ne 1 ] && break
  sleep 1
done

if vault status 2>/dev/null | grep -q '^Initialized *false'; then
  init=$(vault operator init -key-shares=1 -key-threshold=1)
  echo "$init" | awk -F': ' '/^Unseal Key 1:/ { print $2 }' >"$UNSEAL_KEY_FILE"
  chmod 600 "$UNSEAL_KEY_FILE"
  root=$(echo "$init" | awk -F': ' '/^Initial Root Token:/ { print $2 }')
  vault operator unseal "$(cat "$UNSEAL_KEY_FILE")" >/dev/null
  VAULT_TOKEN="$root" vault token create -id="$VAULT_ADMIN_TOKEN" -policy=root -orphan >/dev/null
  VAULT_TOKEN="$root" vault token revoke -self >/dev/null
  echo "vault initialised; admin token is VAULT_ADMIN_TOKEN"
elif vault status 2>/dev/null | grep -q '^Sealed *true'; then
  vault operator unseal "$(cat "$UNSEAL_KEY_FILE")" >/dev/null
  echo "vault unsealed"
fi

wait "$server"
