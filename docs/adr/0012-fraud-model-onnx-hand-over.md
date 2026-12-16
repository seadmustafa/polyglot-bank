# 12. A fraud model trained in Python and run in Rust through ONNX

- Status: Accepted
- Date: 2026-12-16

## Context

fraud-service (Rust) scores every transfer inside the saga with a 50 ms deadline
([ADR 5](0005-fraud-scorer-fallback.md)). Until now it applied fixed rules on amount and device.
The roadmap plans a learned model: trained where data science is comfortable (Python), served
where latency and memory safety matter (Rust). The bank has no labelled fraud data.

## Decision

- **Train on seeded synthetic data** in `ml/fraud-model` (uv project). Genuine and fraudulent
  transfers come from overlapping distributions; the same seed always gives the same data and,
  with the locked dependencies, the same model bytes.
- **Feature set v1 is a contract** written once in Python and once in Rust: log amount, currency,
  hour of day (sine and cosine, UTC), new payee, transfers in the last hour, and amount against the
  customer's usual amount. The model's metadata lists the feature order and carries golden vectors;
  both sides' tests run them.
- **Logistic regression, exported by hand.** Standardisation is folded into the weights and the
  graph is `Sigmoid(MatMul + Add)`, using only standard ONNX operators, so any runtime can run it
  and no `ai.onnx.ml` operator is needed. It is explainable to an analyst and scores in
  microseconds.
- **A quality gate guards the hand-over.** On held-out data: AUC at least 0.95, recall at the
  review threshold (0.4) at least 0.6, false positive rate there at most 1%. Product guardrails
  must also hold: a customer's first small transfer is approved at any hour, and an
  account-takeover burst is declined. A model that fails writes nothing; CI re-checks the
  committed model on every change.
- **fraud-service runs the model with tract**, a pure-Rust ONNX runtime, so the image stays
  distroless with no native library. The model and its metadata are compiled into the binary and
  the SHA-256 is checked before loading; a model that does not load stops the service at start-up.
- **Rules and model together.** The score is the higher of the rules score and the model
  probability, with the existing thresholds (review at 0.4, decline at 0.8). When the model drives
  the score, reason codes say why (`MODEL_HIGH_RISK`, `VELOCITY_1H`, `NEW_PAYEE_HIGH_AMOUNT`), and
  every response names `model_version` and `rules_version`. If inference fails, the rules decide
  alone and `model_version` reads `rules-only-1`.
- **History lives in memory.** Payees, recent transfers and usual amounts are kept per customer by
  each instance. Only approved transfers make a payee known or shape the usual amount; every
  attempt counts towards velocity.

## Consequences

- A new model is a pull request: retrain with `make train-fraud-model`, review the metrics in
  `fraud-v1.json`, and fraud-service's golden tests prove the Rust side agrees.
- The model only knows synthetic patterns. Its thresholds and guardrails are product decisions to
  revisit once real, labelled outcomes exist (analyst decisions from the review queue are the
  natural source).
- In-memory history resets on restart and is not shared between replicas: after a restart every
  payee looks new and no customer has a usual amount, which makes the model slightly stricter for
  a while. A shared store (Valkey) or features from the read side are the next step if fraud-service
  runs more than one instance.
- tract adds about two hundred crates to the build; cargo-deny keeps their licences and advisories
  in check.
