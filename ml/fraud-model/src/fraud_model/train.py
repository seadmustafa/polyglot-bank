"""Training, evaluation, the quality gate and the hand-over artifacts."""

from __future__ import annotations

import hashlib
import json
import math
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any

import numpy as np
import numpy.typing as npt
import onnx
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import roc_auc_score
from sklearn.preprocessing import StandardScaler

from fraud_model.data import Dataset, generate
from fraud_model.export import INPUT_NAME, OUTPUT_NAME, build_model, predict
from fraud_model.features import FEATURE_NAMES, FEATURE_VERSION, Transfer, features

MODEL_VERSION = "fraud-v1"
TRAIN_SEED = 20261216
HOLDOUT_SEED = 7
TRAIN_SIZE = 200_000
HOLDOUT_SIZE = 50_000

# fraud-service's decision thresholds, shared with the rules.
REVIEW_THRESHOLD = 0.4
DECLINE_THRESHOLD = 0.8


@dataclass(frozen=True, slots=True)
class Gate:
    """The minimum a model must reach on held-out data before it may replace the current one."""

    min_auc: float = 0.95
    min_recall_at_review: float = 0.6
    max_false_positive_rate_at_review: float = 0.01


@dataclass(frozen=True, slots=True)
class Metrics:
    auc: float
    recall_at_review: float
    false_positive_rate_at_review: float
    recall_at_decline: float
    false_positive_rate_at_decline: float
    holdout_size: int
    holdout_fraud: int


@dataclass(frozen=True, slots=True)
class Guardrail:
    """A transfer whose outcome is fixed by product decision, whatever the data says."""

    name: str
    transfer: Transfer
    max_probability: float | None = None
    min_probability: float | None = None


def _everyday(hour: float) -> Transfer:
    return Transfer(20.0, "TRY", hour, new_payee=True, transfers_last_hour=0, typical_amount=None)


# A customer's first small transfer is approved at any hour: that is the demo and the e2e path.
GUARDRAILS: tuple[Guardrail, ...] = (
    *(
        Guardrail(f"first small transfer at {h:02d}:00 UTC", _everyday(h), max_probability=0.05)
        for h in range(24)
    ),
    Guardrail(
        "rent to a known payee",
        Transfer(
            15_000.0, "TRY", 9.0, new_payee=False, transfers_last_hour=0, typical_amount=14_000.0
        ),
        max_probability=REVIEW_THRESHOLD,
    ),
    Guardrail(
        "small EUR transfer to a new payee",
        Transfer(25.0, "EUR", 22.0, new_payee=True, transfers_last_hour=1, typical_amount=30.0),
        max_probability=REVIEW_THRESHOLD,
    ),
    Guardrail(
        "account takeover burst",
        Transfer(40_000.0, "TRY", 2.5, new_payee=True, transfers_last_hour=4, typical_amount=300.0),
        min_probability=DECLINE_THRESHOLD,
    ),
    Guardrail(
        "large first transfer to a new payee at night",
        Transfer(9_000.0, "TRY", 1.0, new_payee=True, transfers_last_hour=2, typical_amount=150.0),
        min_probability=REVIEW_THRESHOLD,
    ),
)


# Extra golden vectors in the middle of the probability range, where a runtime that computes
# differently would show it; the guardrails alone sit mostly near 0 and 1.
REFERENCE_CASES: tuple[tuple[str, Transfer], ...] = (
    (
        "larger payment to a known payee",
        Transfer(
            8_000.0, "TRY", 14.0, new_payee=False, transfers_last_hour=0, typical_amount=2_000.0
        ),
    ),
    (
        "large first transfer in the evening",
        Transfer(6_000.0, "TRY", 22.0, new_payee=True, transfers_last_hour=0, typical_amount=None),
    ),
    (
        "evening transfer well above usual",
        Transfer(3_000.0, "TRY", 19.0, new_payee=True, transfers_last_hour=1, typical_amount=800.0),
    ),
)


@dataclass(frozen=True, slots=True)
class Trained:
    """Weights folded over raw features: p = sigmoid(x · weights + bias)."""

    weights: npt.NDArray[np.float64]
    bias: float

    def probabilities(self, x: npt.NDArray[np.float64]) -> npt.NDArray[np.float64]:
        logits = x @ self.weights + self.bias
        return np.asarray(1.0 / (1.0 + np.exp(-logits)), dtype=np.float64)


def fit(data: Dataset) -> Trained:
    """Fits a standardised logistic regression and folds the scaling into the weights."""
    scaler = StandardScaler().fit(data.x)
    classifier = LogisticRegression(max_iter=2_000, solver="lbfgs")
    classifier.fit(scaler.transform(data.x), data.y)
    coef = np.asarray(classifier.coef_[0], dtype=np.float64)
    scale = np.asarray(scaler.scale_, dtype=np.float64)
    mean = np.asarray(scaler.mean_, dtype=np.float64)
    weights = coef / scale
    bias = float(classifier.intercept_[0] - np.sum(coef * mean / scale))
    return Trained(weights=weights, bias=bias)


def evaluate(probabilities: npt.NDArray[np.float64], labels: npt.NDArray[np.int64]) -> Metrics:
    """Measures ranking quality and the error rates at fraud-service's two thresholds."""
    fraud = labels == 1
    genuine = ~fraud
    if not fraud.any() or not genuine.any():
        raise ValueError("evaluation needs both fraud and genuine transfers")

    def rates(threshold: float) -> tuple[float, float]:
        flagged = probabilities >= threshold
        return float(flagged[fraud].mean()), float(flagged[genuine].mean())

    recall_review, fpr_review = rates(REVIEW_THRESHOLD)
    recall_decline, fpr_decline = rates(DECLINE_THRESHOLD)
    return Metrics(
        auc=float(roc_auc_score(labels, probabilities)),
        recall_at_review=recall_review,
        false_positive_rate_at_review=fpr_review,
        recall_at_decline=recall_decline,
        false_positive_rate_at_decline=fpr_decline,
        holdout_size=int(labels.size),
        holdout_fraud=int(fraud.sum()),
    )


def gate_failures(metrics: Metrics, model: onnx.ModelProto, gate: Gate = Gate()) -> list[str]:
    """Returns every reason the model may not ship; an empty list means it passes."""
    failures = []
    if metrics.auc < gate.min_auc:
        failures.append(f"AUC {metrics.auc:.4f} is below {gate.min_auc}")
    if metrics.recall_at_review < gate.min_recall_at_review:
        failures.append(
            f"recall at review {metrics.recall_at_review:.3f} is below {gate.min_recall_at_review}"
        )
    if metrics.false_positive_rate_at_review > gate.max_false_positive_rate_at_review:
        failures.append(
            f"false positive rate at review {metrics.false_positive_rate_at_review:.4f} "
            f"is above {gate.max_false_positive_rate_at_review}"
        )
    x = np.asarray([features(g.transfer) for g in GUARDRAILS], dtype=np.float64)
    for guardrail, p in zip(GUARDRAILS, predict(model, x), strict=True):
        if guardrail.max_probability is not None and p >= guardrail.max_probability:
            failures.append(f"{guardrail.name}: {p:.4f} is not below {guardrail.max_probability}")
        if guardrail.min_probability is not None and p < guardrail.min_probability:
            failures.append(f"{guardrail.name}: {p:.4f} is below {guardrail.min_probability}")
    return failures


def golden_cases(model: onnx.ModelProto) -> list[dict[str, Any]]:
    """Feature vectors and the probability ONNX's reference runtime gives for each.

    fraud-service's tests run the same vectors through its own runtime and compare.
    """
    cases = [(g.name, g.transfer) for g in GUARDRAILS] + list(REFERENCE_CASES)
    x = np.asarray([features(transfer) for _, transfer in cases], dtype=np.float64)
    return [
        {
            "name": name,
            "transfer": asdict(transfer),
            "features": [float(np.float32(v)) for v in row],
            "probability": float(p),
        }
        for (name, transfer), row, p in zip(cases, x, predict(model, x), strict=True)
    ]


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def train(out_dir: Path) -> dict[str, Any]:
    """Trains, gates and writes ``<version>.onnx`` and ``<version>.json`` to ``out_dir``."""
    trained = fit(generate(TRAIN_SIZE, TRAIN_SEED))
    model = build_model(trained.weights, trained.bias, MODEL_VERSION)
    holdout = generate(HOLDOUT_SIZE, HOLDOUT_SEED)
    metrics = evaluate(predict(model, holdout.x), holdout.y)
    failures = gate_failures(metrics, model)
    if failures:
        raise GateError(failures)

    out_dir.mkdir(parents=True, exist_ok=True)
    model_path = out_dir / f"{MODEL_VERSION}.onnx"
    model_path.write_bytes(model.SerializeToString())
    metadata: dict[str, Any] = {
        "model_version": MODEL_VERSION,
        "feature_version": FEATURE_VERSION,
        "feature_names": list(FEATURE_NAMES),
        "input": INPUT_NAME,
        "output": OUTPUT_NAME,
        "sha256": sha256(model_path),
        "thresholds": {"review": REVIEW_THRESHOLD, "decline": DECLINE_THRESHOLD},
        "training": {
            "data": "synthetic",
            "train_seed": TRAIN_SEED,
            "train_size": TRAIN_SIZE,
            "holdout_seed": HOLDOUT_SEED,
            "holdout_size": HOLDOUT_SIZE,
        },
        "metrics": {
            k: (round(v, 6) if isinstance(v, float) else v) for k, v in asdict(metrics).items()
        },
        "golden": golden_cases(model),
    }
    (out_dir / f"{MODEL_VERSION}.json").write_text(json.dumps(metadata, indent=2) + "\n")
    return metadata


def check(model_dir: Path, tolerance: float = 1e-5) -> list[str]:
    """Verifies committed artifacts: checksum, ONNX validity, gate, and golden vectors."""
    model_path = model_dir / f"{MODEL_VERSION}.onnx"
    metadata = json.loads((model_dir / f"{MODEL_VERSION}.json").read_text())
    failures = []
    if sha256(model_path) != metadata["sha256"]:
        return [f"{model_path.name} does not match the checksum in its metadata"]
    model = onnx.load_model_from_string(model_path.read_bytes())
    onnx.checker.check_model(model, full_check=True)
    if metadata["feature_names"] != list(FEATURE_NAMES):
        failures.append("feature names differ from the training code's feature set")
    holdout = generate(HOLDOUT_SIZE, HOLDOUT_SEED)
    failures += gate_failures(evaluate(predict(model, holdout.x), holdout.y), model)
    for case in metadata["golden"]:
        expected = features(Transfer(**case["transfer"]))
        if not all(
            math.isclose(a, float(np.float32(b)), abs_tol=tolerance)
            for a, b in zip(case["features"], expected, strict=True)
        ):
            failures.append(f"golden case {case['name']!r}: features changed")
    golden_x = np.asarray([case["features"] for case in metadata["golden"]], dtype=np.float64)
    for case, p in zip(metadata["golden"], predict(model, golden_x), strict=True):
        if abs(p - case["probability"]) > tolerance:
            failures.append(f"golden case {case['name']!r}: {p} != {case['probability']}")
    return failures


class GateError(Exception):
    """The trained model did not reach the quality gate; nothing was written."""

    def __init__(self, failures: list[str]) -> None:
        super().__init__("; ".join(failures))
        self.failures = failures
