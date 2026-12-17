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
out, which is acceptable. Moving the secret to Vault is planned with the other Vault work in
Phase 6; on Kubernetes it comes from a Secret (ADR 15).

## Amendment (Phase 5): one refresh per session

Keycloak rotates refresh tokens and refuses one that was already used. A page load sends several
API calls at once, and once the access token was near expiry each of them refreshed with the same
token; the refused ones ended the customer's session. It came up while building the session load
test.

- Within a replica, refreshes are serialised per session (a striped lock). A request that waited
  reloads the session and uses the tokens the first one stored.
- Across replicas, a request whose refresh is refused reloads the session for up to half a
  second; if another replica stored new tokens in that time it uses them. Only then does a
  refused refresh end the session, so revocation still takes effect.
