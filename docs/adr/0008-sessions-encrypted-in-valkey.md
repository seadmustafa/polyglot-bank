# 8. Gateway sessions live encrypted in Valkey

- Status: Accepted
- Date: 2026-12-12

## Context

The gateway keeps OAuth tokens server-side (ADR 6), so it needs a session store shared by all
replicas. A store dump must not hand an attacker working sessions or readable tokens.

## Decision

- The browser holds only a 256-bit random id in a `__Host-` cookie (httpOnly, Secure,
  SameSite=Strict); a new id is issued at every login.
- The Valkey key is an HMAC of that id; the value is AES-256-GCM encrypted with the key bound as
  associated data. Both keys are derived from `SESSION_SECRET`.
- Sessions expire after 30 minutes idle, matching Keycloak's SSO idle timeout; access tokens are
  refreshed 30 s before expiry, and a refused refresh ends the session.
- Login state (PKCE verifier, nonce) is single-use and bound to the browser by a short-lived
  cookie, which blocks login CSRF.

## Consequences

A leaked Valkey snapshot is useless without the secret. Rotating `SESSION_SECRET` signs everyone
out, which is acceptable. Phase 5 moves the secret to Vault.
