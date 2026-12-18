# Services

One page per deployable: what it owns, the interfaces it offers and uses, its data model and the
flows it takes part in. The cross-cutting design is in [architecture.md](../architecture.md); the
journeys that span services are in [journeys.md](../journeys.md).

| Service | Language | Owns | Page |
| --- | --- | --- | --- |
| web-app | TypeScript, React | The customer and analyst screens | [web-app.md](web-app.md) |
| edge-gateway | Go | Sessions, tokens, CSRF, rate limits, routing | [edge-gateway.md](edge-gateway.md) |
| customer-service | Kotlin | Customer profile and KYC status | [customer-service.md](customer-service.md) |
| ledger-service | Java | Accounts, balances, the double-entry journal, holds | [ledger-service.md](ledger-service.md) |
| payment-service | Java | Transfers, the saga, fraud reviews | [payment-service.md](payment-service.md) |
| fraud-service | Rust | Transfer risk scores | [fraud-service.md](fraud-service.md) |
| notification-service | Go | Customer notifications and e-mail delivery | [notification-service.md](notification-service.md) |
| insights-service | Python | Transaction history and statements (read side) | [insights-service.md](insights-service.md) |

Every page follows the same outline, checked in CI by
[`scripts/check-service-docs.sh`](../../scripts/check-service-docs.sh): **Responsibilities**,
**Interfaces**, **Data**, **Flows**, **Failure behaviour** and **Run and test**.

## System context (C4 level 1)

Who uses the bank and which outside systems it depends on.

```mermaid
flowchart TB
    customer(["Retail customer<br/><i>person</i>"])
    analyst(["Fraud analyst<br/><i>person</i>"])
    sre(["Platform engineer<br/><i>person</i>"])

    bank["<b>Polyglot Bank</b><br/>Accounts, transfers, fraud screening,<br/>history and notifications"]

    idp["Keycloak<br/><i>identity provider</i>"]
    mail["SMTP relay<br/><i>Mailpit locally</i>"]
    kyc["KYC provider<br/><i>stubbed</i>"]
    obs["Grafana LGTM<br/><i>traces, metrics, logs</i>"]

    customer -- "Signs in, opens accounts,<br/>sends money (HTTPS)" --> bank
    analyst -- "Reviews held transfers (HTTPS)" --> bank
    sre -- "Watches SLOs, replays dead letters" --> obs
    bank -- "OIDC code flow, client credentials" --> idp
    bank -- "Sends e-mail (SMTP)" --> mail
    bank -- "Verifies identity documents" --> kyc
    bank -- "OTLP" --> obs
```

## Containers (C4 level 2)

Every box is a deployable. Solid arrows are synchronous calls; dashed arrows go through Kafka.
customer, ledger, payment, notification and insights each own a PostgreSQL database that no other
service reads.

```mermaid
flowchart LR
    browser(["Browser"])

    subgraph edge["Edge"]
        web["web-app<br/><i>React, nginx</i>"]
        gw["edge-gateway<br/><i>Go</i>"]
        valkey[("Valkey<br/>sessions")]
    end

    subgraph core["Core services"]
        cust["customer-service<br/><i>Kotlin</i>"]
        ledger["ledger-service<br/><i>Java</i>"]
        pay["payment-service<br/><i>Java</i>"]
        fraud["fraud-service<br/><i>Rust</i>"]
    end

    subgraph reads["Read side and messaging"]
        notif["notification-service<br/><i>Go</i>"]
        insights["insights-service<br/><i>Python</i>"]
    end

    kafka{{"Kafka<br/>customer, ledger, payment events"}}
    debezium["Kafka Connect<br/>Debezium outbox relay"]
    kc["Keycloak"]

    browser -- "HTTPS, session cookie" --> web
    web -- "/auth and /v1 proxied" --> gw
    gw --- valkey
    gw -- "OIDC" --> kc
    gw -- "Bearer token" --> cust
    gw --> ledger
    gw --> pay
    gw --> notif
    gw --> insights
    ledger -- "KYC check, token relay" --> cust
    pay -- "Owner check, token relay" --> cust
    pay -- "gRPC, 50 ms deadline" --> fraud
    pay -- "Reserve, commit, release<br/>service token" --> ledger
    notif -- "Contact details<br/>service token" --> cust
    insights -- "Owner check, token relay" --> cust

    cust & ledger & pay -. "outbox rows" .-> debezium
    debezium -.-> kafka
    kafka -.-> notif
    kafka -.-> insights
```

The browser talks only to the web app's origin; nginx passes `/auth` and `/v1` to the gateway,
which keeps the access token server-side ([ADR 6](../adr/0006-gateway-as-token-handler.md)). Services that need another
service's data on the customer's behalf relay the customer's token
([ADR 7](../adr/0007-kyc-check-by-token-relay.md)); background work uses a service identity of
its own ([ADR 9](../adr/0009-synchronous-ledger-commands-and-saga-recovery.md),
[ADR 10](../adr/0010-notifications-from-events.md)).
