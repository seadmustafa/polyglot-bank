# fraud-model

Trains the fraud model that fraud-service runs, and hands it over as ONNX
([ADR 0012](../../docs/adr/0012-fraud-model-onnx-hand-over.md)).

```bash
uv sync
uv run fraud-model train   # train, gate, write services/fraud-service/models/fraud-v1.{onnx,json}
uv run fraud-model check   # verify the committed model: checksum, ONNX, gate, golden vectors
uv run pytest              # tests with coverage (80% gate)
```

Or `make train-fraud-model` from the repository root.

Both commands take `--dir` for another model directory. It must resolve inside the repository
(after `..` and symlinks), so a mistyped or generated path cannot write or read anywhere else;
anything outside exits with status 2 before any work starts.

- **Data** is synthetic and seeded ([`data.py`](src/fraud_model/data.py)): the bank has no real
  fraud labels. The same seed always gives the same data, so training is reproducible.
- **Features v1** ([`features.py`](src/fraud_model/features.py)) are the contract with
  fraud-service, which computes them in Rust ([`features.rs`](../../services/fraud-service/src/features.rs)).
- **Model**: a standardised logistic regression, with the scaling folded into the weights and
  exported as `sigmoid(x · w + b)` using only standard ONNX operators
  ([`export.py`](src/fraud_model/export.py)).
- **Quality gate** ([`train.py`](src/fraud_model/train.py)): on held-out data, AUC at least 0.95,
  recall at the review threshold at least 0.6 and a false positive rate there of at most 1%. Product
  guardrails must hold too: a customer's first small transfer is approved at any hour, and an
  account-takeover burst is declined. A model that fails writes nothing.
- **Golden vectors** in `fraud-v1.json` let fraud-service's tests check that Rust computes the same
  features and the same probabilities as the training runtime.
