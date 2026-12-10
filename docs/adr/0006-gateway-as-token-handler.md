# 6. The gateway holds OAuth tokens (BFF token handler)

- Status: Accepted
- Date: 2026-12-11

## Context

Single-page apps that keep access tokens in JavaScript expose them to any XSS bug.

## Decision

The Go gateway is a confidential OIDC client. It performs the authorization code flow with PKCE,
keeps tokens server-side, and gives the browser only an httpOnly, Secure, SameSite=Strict
`__Host-` session cookie. State-changing requests also require a CSRF token. Services still
validate the JWT the gateway forwards, and check resource ownership themselves.

## Consequences

Tokens never reach the browser. The gateway becomes stateful (sessions in Valkey) and must scale
with that in mind.
