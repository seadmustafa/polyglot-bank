#!/bin/sh
# Enables Transit encryption, creates the key used for PII fields, and gives customer-service an
# AppRole that may only encrypt and decrypt with that key (ADR 18). Idempotent.
#
# Needs VAULT_ADDR and VAULT_TOKEN (an admin token), and CUSTOMER_VAULT_ROLE_ID and
# CUSTOMER_VAULT_SECRET_ID (from make env) for the AppRole.
set -eu
vault secrets list | grep -q '^transit/' || vault secrets enable transit
vault read transit/keys/pii >/dev/null 2>&1 || vault write -f transit/keys/pii type=aes256-gcm96
vault write transit/keys/pii/config deletion_allowed=false >/dev/null
echo "transit/keys/pii ready"

: "${CUSTOMER_VAULT_ROLE_ID:?run make env}"
: "${CUSTOMER_VAULT_SECRET_ID:?run make env}"
vault auth list | grep -q '^approle/' || vault auth enable approle
vault policy write customer-pii - >/dev/null <<'POLICY'
# Encrypt and decrypt with the PII key; nothing else, not even reading the key's metadata.
path "transit/encrypt/pii" { capabilities = ["update"] }
path "transit/decrypt/pii" { capabilities = ["update"] }
POLICY
vault write auth/approle/role/customer-service \
  token_policies=customer-pii token_type=service token_ttl=1h token_max_ttl=4h \
  secret_id_ttl=0 secret_id_num_uses=0 >/dev/null
vault write auth/approle/role/customer-service/role-id role_id="$CUSTOMER_VAULT_ROLE_ID" >/dev/null
if ! vault write auth/approle/role/customer-service/secret-id/lookup \
  secret_id="$CUSTOMER_VAULT_SECRET_ID" 2>/dev/null | grep -q secret_id_accessor; then
  vault write auth/approle/role/customer-service/custom-secret-id \
    secret_id="$CUSTOMER_VAULT_SECRET_ID" >/dev/null
fi
echo "approle customer-service ready"
