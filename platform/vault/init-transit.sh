#!/bin/sh
# Enables Transit encryption and creates the key used for PII fields. Idempotent.
set -eu
vault secrets list | grep -q '^transit/' || vault secrets enable transit
vault read transit/keys/pii >/dev/null 2>&1 || vault write -f transit/keys/pii type=aes256-gcm96
vault write transit/keys/pii/config deletion_allowed=false >/dev/null
echo "transit/keys/pii ready"
