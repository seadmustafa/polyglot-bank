# 18. Customer PII encrypted with Vault Transit

- Status: Accepted
- Date: 2026-12-18

## Context

customer-service stores each customer's e-mail address and display name. Disk encryption and TLS
protect them on the disk and on the wire, but not in the places a database copy ends up: a
backup, a replica, a dump taken for debugging, a leaked snapshot. Anyone who can read the table
can read the data.

A key in the service's configuration would only move the problem: the key would sit next to the
database credentials, and rotating it would mean re-encrypting every row.

## Decision

- **Encrypt the two PII columns with HashiCorp Vault's Transit engine.** The key (`pii`,
  AES-256-GCM) never leaves Vault; customer-service sends plaintext and gets `vault:v1:…`
  ciphertext back, and the reverse on read. Both fields of a row travel in one batch call.
- **customer-service may only encrypt and decrypt.** It signs in with an AppRole whose policy
  allows `transit/encrypt/pii` and `transit/decrypt/pii` and nothing else: not reading or
  exporting the key, not rotating it. Tokens last an hour; the service signs in again before a
  third of the lease is left, and once more if Vault refuses a token.
- **Fail closed.** If Vault is unreachable, reads and writes of customers answer `503`; nothing
  is ever stored in the clear as a fallback.
- **Encryption is a port** (`PiiCipher` in the domain), implemented by an adapter over Vault's
  HTTP API with Spring's `RestClient`, so the domain and the repository do not know about Vault.
- **Existing rows are encrypted at start-up** by a backfill that pages through plaintext rows and
  updates each only if it still holds what was read. Until then, a stored value that is not a
  ciphertext is read as it is.
- **Locally, Vault keeps its data.** Compose ran Vault in `-dev` mode, which keeps everything in
  memory: a restart would lose the key and every customer with it. It now runs as a server with
  file storage, initialised and unsealed by [`server.sh`](../../platform/vault/server.sh), which
  keeps the single unseal key in the data volume. That is acceptable only on a laptop; a real
  installation uses auto-unseal from a cloud KMS ([operations.md](../operations.md)).

## Consequences

- A copy of `customer_db` reveals subjects and KYC states but no names or addresses.
- Each customer read or write costs one round trip to Vault (a few milliseconds in the same
  network). Customers are read once per request, so this does not reach the SLOs' 500 ms.
- Rotating the key (`vault write -f transit/keys/pii/rotate`) needs no downtime: new rows use the
  new version, old ciphertexts still decrypt, and `transit/rewrap` can move them forward.
- Search by e-mail is not possible on ciphertext. No query needs it today; if one does, store an
  HMAC of the normalised address (Transit's `hmac` endpoint) beside the ciphertext.
- Vault becomes a dependency of customer-service; it is in the readiness path only when a
  request needs a customer.
