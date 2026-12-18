# web-app

TypeScript, React 19, Vite · served by unprivileged nginx on 8080 (5173 in development) ·
[source](../../apps/web-app)

## Responsibilities

- The customer's screens: sign in, profile and identity verification, accounts and deposits,
  transfers, activity and statements, notifications.
- Calls only the gateway, on the same origin: nginx passes `/auth/` and `/v1/` to edge-gateway,
  so the browser never holds a token and needs no CORS.
- Sends the session's CSRF token on every write and an `Idempotency-Key` on every money movement.
- Serves strict security headers (CSP without inline script, `frame-ancestors 'none'`) from
  [`security-headers.conf`](../../apps/web-app/security-headers.conf).

There is no analyst screen yet; analysts use the review API directly
([journeys.md](../journeys.md#fraud-review)).

## Interfaces

| Direction | Interface | Detail |
| --- | --- | --- |
| Offers | Static assets on `/` | Built by Vite, cached by hash |
| Uses | `GET /v1/notifications/stream` | Server-sent events; nginx passes them unbuffered |
| Uses | `/auth/*`, `/v1/*` on edge-gateway | Typed client generated from [`public-api.v1.yaml`](../../contracts/openapi/public-api.v1.yaml) with `openapi-typescript` and called through `openapi-fetch` |

## Data

The app keeps no data of its own beyond the TanStack Query cache in memory. Server state is
fetched per screen:

```mermaid
classDiagram
    class SessionState {
        authenticated
        user
        csrfToken
    }
    class Customer {
        customerId
        displayName
        kycStatus
    }
    class Account {
        accountId
        iban
        currency
        status
        bookedBalance
        availableBalance
    }
    class Transfer {
        transferId
        destinationIban
        amount
        state
        failureReason
    }
    class Transaction {
        transactionId
        direction
        amount
        category
        balanceAfter
    }
    class Notification {
        notificationId
        kind
        title
        body
    }
    SessionState --> Customer : GET /v1/me
    Customer --> Account : GET /v1/accounts
    Account --> Transaction : GET /v1/transactions
    Customer --> Transfer : GET /v1/transfers
    Customer --> Notification : GET /v1/notifications
```

## Flows

```mermaid
flowchart LR
    start(["Open the app"]) --> s{"GET /auth/session"}
    s -- "signed out" --> out["Sign-in screen"] --> login["/auth/login<br/>Keycloak"] --> start
    s -- "signed in" --> me["GET /v1/me"]
    me --> kyc{"KYC status"}
    kyc -- "AWAITING_DOCUMENTS" --> submit["Submit documents"] --> me
    kyc -- "APPROVED" --> dash["Dashboard: accounts, transfers,<br/>activity, notifications"]
    kyc -- "IN_REVIEW or REJECTED" --> wait["Status message"]
```

New notifications are pushed: the app keeps an `EventSource` on `/v1/notifications/stream` and
reloads the list on `ready`, `resync` and every `notification`; a transfer's notification also
reloads balances, transfers and history. Without a live stream (no `EventSource`, or while it
reconnects) the list polls every 5 seconds. Transfers still in flight are re-read every 2
seconds until they reach a final state or `HELD_FOR_REVIEW`.

## Failure behaviour

| Failure | Behaviour |
| --- | --- |
| Session expired | `GET /auth/session` reports signed out and the sign-in screen is shown |
| `409` or `422` problem | The problem's `detail` is shown next to the form |
| Network error on a transfer or deposit | Retrying the same request reuses its `Idempotency-Key`, so the money moves once |

## Run and test

```sh
cd apps/web-app && pnpm install && pnpm test && pnpm build
pnpm dev                       # http://localhost:5173, proxies to the gateway
```

Vitest and Testing Library cover the components against a mocked API; the Playwright journeys in
[`tests/e2e`](../../tests/e2e) run the real stack.
