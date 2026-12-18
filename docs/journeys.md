# User journeys

How the three personas use the bank, end to end and across services. Each journey links to the
service pages that own its steps; the automated version of each is named under it.

| Persona | Goal | Journeys |
| --- | --- | --- |
| Retail customer | Open an account on a phone, send money, know it arrived | [Onboarding](#onboarding), [Sending money](#sending-money) |
| Fraud analyst | Clear held transfers, with the reasons behind each score | [Fraud review](#fraud-review) |
| Platform engineer | Keep the SLOs, find a slow or failed transfer, recover safely | [Incident triage](#incident-triage) |

## Onboarding

The customer signs in, verifies identity and opens a first account.

```mermaid
journey
    title Retail customer: from sign-in to a funded account
    section Sign in
      Open the app: 4: Customer
      Sign in at Keycloak: 3: Customer, edge-gateway
    section Verify identity
      Submit documents: 3: Customer, customer-service
      Read "Identity verified": 5: Customer, notification-service
    section Open and fund
      Open a TRY account: 5: Customer, ledger-service
      Deposit 500 TRY: 5: Customer, ledger-service
```

```mermaid
sequenceDiagram
    autonumber
    actor C as Customer
    participant G as edge-gateway
    participant CU as customer-service
    participant L as ledger-service
    participant K as Kafka
    participant N as notification-service
    C->>G: Sign in (OIDC code flow)
    C->>G: GET /v1/me
    G->>CU: GET /v1/me
    CU->>CU: Create customer, AWAITING_DOCUMENTS
    CU-->>K: CustomerRegistered (outbox)
    C->>G: POST /v1/me/kyc
    G->>CU: Submit documents
    CU->>CU: Verifier approves, APPROVED
    CU-->>K: KycApproved (outbox)
    K-->>N: KycApproved
    N->>N: "Identity verified" notification and e-mail
    C->>G: POST /v1/accounts (Idempotency-Key)
    G->>L: Open account
    L->>CU: GET /v1/me (token relay): APPROVED?
    L->>L: Account, IBAN, AccountOpened (outbox)
    C->>G: POST /v1/accounts/{id}/deposits
    G->>L: Journal DEPOSIT, FundsDeposited (outbox)
```

Services: [edge-gateway](services/edge-gateway.md), [customer-service](services/customer-service.md),
[ledger-service](services/ledger-service.md), [notification-service](services/notification-service.md).
Automated by the Playwright journey in [`tests/e2e`](../tests/e2e).

## Sending money

The customer sends money to another Polyglot Bank account and sees it complete.

```mermaid
journey
    title Retail customer: sending money
    section Send
      Pick account and enter IBAN: 4: Customer
      Confirm the amount: 4: Customer, payment-service
    section Bank works
      Fraud screening: 5: payment-service, fraud-service
      Hold and settle: 5: payment-service, ledger-service
    section Confirmation
      See COMPLETED in the list: 5: Customer
      Read "Transfer sent": 5: Customer, notification-service
      See it in the history: 5: Customer, insights-service
```

The saga and its compensation are drawn on the [payment-service](services/payment-service.md#flows)
page. When the destination is refused, the hold is released and the customer reads "Transfer
failed ... No money left your account". When the scorer is down, small transfers still complete
and large ones wait for review ([ADR 5](adr/0005-fraud-scorer-fallback.md)).

Automated by the transfer journeys and the chaos journeys (ledger and Kafka stopped mid-transfer)
in [`tests/e2e`](../tests/e2e).

## Fraud review

An analyst clears a transfer that the scorer held.

```mermaid
journey
    title Fraud analyst: clearing the review queue
    section Find work
      List held transfers: 4: Analyst, payment-service
      Read score and reason codes: 4: Analyst
    section Decide
      Approve or reject with a note: 4: Analyst, payment-service
    section Outcome
      Saga resumes or ends REJECTED: 5: payment-service, ledger-service
      Customer is told: 5: Customer, notification-service
```

```mermaid
sequenceDiagram
    autonumber
    actor A as Analyst
    participant G as edge-gateway
    participant P as payment-service
    participant L as ledger-service
    participant K as Kafka
    A->>G: GET /v1/fraud/reviews (role analyst)
    G->>P: Pending reviews, oldest first
    P-->>A: transferId, score, reason codes, model version
    A->>G: POST /v1/fraud/reviews/{transferId}/decision {APPROVE, note}
    G->>P: Record decision, decided_by, decided_at
    P->>L: Reserve, then commit
    P-->>K: TransferStateChanged COMPLETED
```

There is no analyst screen; the review API is used directly. A customer token gets `403` on both
endpoints. Service: [payment-service](services/payment-service.md).

## Incident triage

A platform engineer is paged by an SLO burn-rate alert and finds the cause.

```mermaid
journey
    title Platform engineer: from alert to recovery
    section Detect
      Burn-rate alert fires: 2: SRE
      Open the SLO dashboard: 4: SRE
    section Diagnose
      Find a slow transfer's trace: 4: SRE
      See the slow span and service: 5: SRE
    section Recover
      Fix or restart the dependency: 3: SRE
      Saga recovery finishes stuck transfers: 5: payment-service
      Replay dead letters: 4: SRE
      Reconcile ledger and read side: 5: SRE
```

Every transfer is one trace across the gateway, payment, fraud, ledger and the Kafka consumers
([ADR 13](adr/0013-one-trace-per-transfer.md)). The steps and commands (`make replay-dlq`,
`make reconcile`, `make check-traces`) are in [operations.md](operations.md); the objectives and
alerts are in [slos.md](slos.md).
