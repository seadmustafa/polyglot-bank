# edge-gateway

Go · port 8080 · [source](../../services/edge-gateway)

## Responsibilities

- Runs the browser sign-in as a backend-for-frontend: OIDC code flow with PKCE against Keycloak,
  tokens kept server-side, an `httpOnly` session cookie in the browser
  ([ADR 6](../adr/0006-gateway-as-token-handler.md)).
- Stores sessions encrypted in Valkey, so any replica can serve any request
  ([ADR 8](../adr/0008-sessions-encrypted-in-valkey.md)).
- Refreshes access tokens 30 seconds before they expire, once per session even across replicas.
- Requires the `X-CSRF-Token` header on every state-changing `/v1` request.
- Rate-limits sign-in by client IP and API calls by session.
- Routes `/v1/*` to the owning service with the customer's access token as a bearer token, and
  starts the trace every downstream span joins.
- Passes the notification stream (server-sent events) through as it is written, for up to five
  minutes instead of the 15-second write timeout of every other response.

## Interfaces

| Direction | Interface | Detail |
| --- | --- | --- |
| Offers | `GET /auth/login`, `GET /auth/callback` | Start and finish sign-in; rate-limited per IP |
| Offers | `GET /auth/session`, `POST /auth/logout` | Session probe with the CSRF token; sign-out |
| Offers | `/v1/*` | Proxied; see the routing table below |
| Uses | Keycloak | Discovery, token, refresh and end-session endpoints |
| Uses | Valkey | Sessions and rate-limit counters |

| Prefix | Upstream |
| --- | --- |
| `/v1/me` | [customer-service](customer-service.md) |
| `/v1/accounts` | [ledger-service](ledger-service.md) |
| `/v1/transfers`, `/v1/fraud/reviews` | [payment-service](payment-service.md) |
| `/v1/notifications`, `/v1/notifications/stream` | [notification-service](notification-service.md) |
| `/v1/transactions`, `/v1/statements` | [insights-service](insights-service.md) |

The public contract is [`public-api.v1.yaml`](../../contracts/openapi/public-api.v1.yaml).

## Data

The gateway has no database. A session in Valkey holds the subject, the access, refresh and ID
tokens, their expiry and the CSRF token, encrypted with AES-GCM under a key derived from `SESSION_SECRET`; the cookie carries only the
session id.
Login state (PKCE verifier, nonce, return path) lives for 10 minutes and is bound to the browser
by a short-lived `SameSite=Lax` cookie that survives the redirect back from Keycloak.

## Flows

Sign-in, as drawn in [signin-flow](../diagrams/signin-flow-light.svg):

```mermaid
sequenceDiagram
    autonumber
    actor B as Browser
    participant G as edge-gateway
    participant V as Valkey
    participant K as Keycloak
    B->>G: GET /auth/login
    G->>V: Save state, nonce, PKCE verifier (10 min)
    G-->>B: 302 to Keycloak authorize
    B->>K: Sign in
    K-->>B: 302 /auth/callback?code&state
    B->>G: GET /auth/callback
    G->>V: Load and delete login state
    G->>K: Exchange code + verifier
    K-->>G: Access, refresh and ID tokens
    G->>V: Save encrypted session
    G-->>B: 302 to app, session cookie (httpOnly, Secure, SameSite=Strict)
    B->>G: GET /auth/session
    G-->>B: Subject, roles, CSRF token
```

An API call: the gateway loads the session, refreshes the token if it is within 30 seconds of
expiry, checks the CSRF header on writes, applies the per-session limit and proxies with
`Authorization: Bearer`.

## Failure behaviour

| Failure | Behaviour |
| --- | --- |
| Valkey down | `/health/ready` fails; signed-in requests get `503`, nothing is served without a session check |
| Refresh token rejected | Session deleted, `401`; the web app sends the user to sign in |
| Two replicas refresh at once | The loser waits up to 5 × 100 ms for the winner's tokens instead of failing |
| Upstream down | `502` with a problem body; the trace shows which upstream |
| Rate limit hit | `429` with `Retry-After` |

## Run and test

```sh
make up                                  # infrastructure only
cd services/edge-gateway && go test ./...
```

Unit tests cover the flow against an in-process OIDC provider (`internal/oidc/oidctest`), the
refresh race, routing and trace propagation.
