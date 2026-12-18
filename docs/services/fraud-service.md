# fraud-service

Rust, tonic and axum · gRPC on 9090, HTTP health on 8084 · [source](../../services/fraud-service)

## Responsibilities

- Scores a transfer before any money is held and answers `APPROVE`, `REVIEW` or `DECLINE` with a
  score in `[0, 1]`, reason codes and the model and rules versions that produced it.
- Combines deterministic rules with a logistic-regression model trained in Python and served
  through ONNX; the higher of the two scores decides
  ([ADR 12](../adr/0012-fraud-model-onnx-hand-over.md)).
- Answers well inside the caller's 50 ms deadline; its SLO is 99.9% of scores within 25 ms
  ([slos.md](../slos.md)).
- Returns the same decision when a transfer is scored again, so payment-service can retry safely.

## Interfaces

| Direction | Interface | Detail |
| --- | --- | --- |
| Offers | `polyglotbank.fraud.v1.FraudService/ScoreTransfer` | [fraud.proto](../../contracts/proto/polyglotbank/fraud/v1/fraud.proto); called by payment-service |
| Offers | `GET /health/live`, `/health/ready`, `/info` | HTTP on 8084; `/info` names the model and rules versions |

| Score | Decision |
| --- | --- |
| below 0.4 | `APPROVE` |
| 0.4 to below 0.8 | `REVIEW` |
| 0.8 and above | `DECLINE` |

| Reason code | Raised when |
| --- | --- |
| `VERY_HIGH_AMOUNT`, `HIGH_AMOUNT` | Amount at or above 100,000 or 10,000 |
| `MISSING_DEVICE_HASH` | The request carries no device fingerprint |
| `MODEL_HIGH_RISK` | The model's probability reached the review threshold |
| `VELOCITY_1H` | With the model: three or more transfers in the previous hour |
| `NEW_PAYEE_HIGH_AMOUNT` | With the model: a first payment to this IBAN that is large or three times the usual amount |

## Data

No database. The service keeps two bounded in-memory structures:

- **Decision cache**, keyed by transfer id (100,000 entries by default,
  `FRAUD_DECISION_CACHE_SIZE`), so a retried call gets the first answer.
- **Customer history** for the model's features: submission times in the last hour, known payees
  and the mean approved amount per currency.

Both start empty after a restart and fill from traffic. Feature set v1 is computed exactly as
[`features.py`](../../ml/fraud-model/src/fraud_model/features.py) does, and golden vectors in the
model's metadata check both sides.

```mermaid
classDiagram
    class ScoreTransferRequest {
        transfer_id
        customer_id
        source_account_id
        destination_iban
        amount
        submitted_at
        device_hash
    }
    class TransferFacts {
        amount
        utc_hour
        new_payee
        transfers_last_hour
        typical_amount
    }
    class ScoreTransferResponse {
        decision
        score
        reason_codes
        model_version
        rules_version
    }
    ScoreTransferRequest --> TransferFacts : history lookup
    TransferFacts --> ScoreTransferResponse : rules + model
```

## Flows

```mermaid
flowchart LR
    req["ScoreTransfer"] --> cached{"Seen this<br/>transfer id?"}
    cached -- yes --> same["Return the cached decision"]
    cached -- no --> rules["Rules score<br/>amount bands, device"]
    rules --> model{"Model loaded?"}
    model -- yes --> prob["Model probability<br/>from TransferFacts"]
    model -- no --> decide
    prob --> decide["max(rules, model)<br/>then thresholds"]
    decide --> record["Record in history and cache"]
    record --> resp["Decision, score, reasons"]
```

## Failure behaviour

| Failure | Behaviour |
| --- | --- |
| Model fails to load or to score | The rules decide alone and the response says `rules-only-1` |
| Invalid amount or currency | gRPC `INVALID_ARGUMENT` |
| Service down or slower than 50 ms | payment-service applies its fallback ([ADR 5](../adr/0005-fraud-scorer-fallback.md)) |

## Run and test

```sh
cd services/fraud-service && cargo test --locked
make perf-fraud        # k6 gRPC load test against the SLO
```

Unit tests cover the thresholds, every reason code, the feature formulas against the golden
vectors and idempotent rescoring.
