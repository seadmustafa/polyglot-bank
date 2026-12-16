import json
from pathlib import Path

import numpy as np
import pytest

from fraud_model import train as training
from fraud_model.data import generate
from fraud_model.export import build_model, predict
from fraud_model.features import FEATURE_NAMES


@pytest.fixture
def small_training(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(training, "TRAIN_SIZE", 60_000)
    monkeypatch.setattr(training, "HOLDOUT_SIZE", 20_000)


def test_folded_weights_match_onnx_and_rank_fraud_first() -> None:
    data = generate(40_000, 11)
    trained = training.fit(data)
    model = build_model(trained.weights, trained.bias, "fraud-test")
    holdout = generate(10_000, 12)
    np.testing.assert_allclose(
        predict(model, holdout.x), trained.probabilities(holdout.x), atol=1e-5
    )
    metrics = training.evaluate(trained.probabilities(holdout.x), holdout.y)
    assert metrics.auc > 0.95
    assert metrics.holdout_size == 10_000


def test_evaluation_needs_both_classes() -> None:
    with pytest.raises(ValueError, match="both"):
        training.evaluate(np.array([0.1, 0.2]), np.array([0, 0]))


def test_the_gate_names_every_failure() -> None:
    weights = np.zeros(len(FEATURE_NAMES))
    model = build_model(weights, 0.0, "fraud-test")  # everything scores 0.5
    metrics = training.Metrics(
        auc=0.5,
        recall_at_review=0.1,
        false_positive_rate_at_review=0.5,
        recall_at_decline=0.0,
        false_positive_rate_at_decline=0.0,
        holdout_size=10,
        holdout_fraud=1,
    )
    failures = training.gate_failures(metrics, model)
    assert any("AUC" in f for f in failures)
    assert any("recall at review" in f for f in failures)
    assert any("false positive rate" in f for f in failures)
    assert any("first small transfer at 03:00 UTC" in f for f in failures)
    assert any("account takeover burst" in f for f in failures)


def test_train_writes_a_model_that_passes_check(tmp_path: Path, small_training: None) -> None:
    metadata = training.train(tmp_path)
    assert metadata["feature_names"] == list(FEATURE_NAMES)
    assert metadata["metrics"]["auc"] >= training.Gate().min_auc
    names = [case["name"] for case in metadata["golden"]]
    assert "first small transfer at 00:00 UTC" in names
    assert "large first transfer in the evening" in names
    assert training.check(tmp_path) == []


def test_train_writes_nothing_when_the_gate_fails(
    tmp_path: Path, small_training: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(training, "Gate", lambda: training.Gate(min_auc=1.01))
    monkeypatch.setattr(training, "gate_failures", lambda m, model, gate=None: ["AUC too low"])
    with pytest.raises(training.GateError, match="AUC too low"):
        training.train(tmp_path / "out")
    assert not (tmp_path / "out").exists()


def test_check_catches_tampering(tmp_path: Path, small_training: None) -> None:
    training.train(tmp_path)
    model_path = tmp_path / f"{training.MODEL_VERSION}.onnx"
    meta_path = tmp_path / f"{training.MODEL_VERSION}.json"
    metadata = json.loads(meta_path.read_text())

    metadata["golden"][0]["probability"] = 0.5
    metadata["golden"][1]["features"][0] = 99.0
    metadata["feature_names"] = list(reversed(metadata["feature_names"]))
    meta_path.write_text(json.dumps(metadata))
    failures = training.check(tmp_path)
    assert any("feature names differ" in f for f in failures)
    assert any("features changed" in f for f in failures)
    assert any("!=" in f for f in failures)

    model_path.write_bytes(model_path.read_bytes() + b"\x00")
    assert training.check(tmp_path) == [
        f"{model_path.name} does not match the checksum in its metadata"
    ]


def test_the_committed_model_passes_check(committed_models: Path) -> None:
    assert training.check(committed_models) == []


def test_guardrails_cover_every_hour_of_a_first_small_transfer() -> None:
    hours = {g.transfer.utc_hour for g in training.GUARDRAILS if g.name.startswith("first small")}
    assert hours == {float(h) for h in range(24)}
