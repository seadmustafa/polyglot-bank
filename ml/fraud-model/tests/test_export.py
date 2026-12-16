import numpy as np
import onnx
import pytest

from fraud_model.export import INPUT_NAME, OUTPUT_NAME, build_model, predict
from fraud_model.features import FEATURE_NAMES, FEATURE_VERSION


def test_the_graph_uses_only_standard_operators_and_carries_its_contract() -> None:
    weights = np.arange(1, len(FEATURE_NAMES) + 1, dtype=np.float64) / 10
    model = build_model(weights, -1.0, "fraud-test")
    assert [node.op_type for node in model.graph.node] == ["MatMul", "Add", "Sigmoid"]
    assert {opset.domain for opset in model.opset_import} == {""}
    assert model.graph.input[0].name == INPUT_NAME
    assert model.graph.output[0].name == OUTPUT_NAME
    props = {p.key: p.value for p in model.metadata_props}
    assert props == {
        "model_version": "fraud-test",
        "feature_version": FEATURE_VERSION,
        "feature_names": ",".join(FEATURE_NAMES),
    }
    onnx.checker.check_model(model, full_check=True)


def test_prediction_is_the_logistic_function() -> None:
    weights = np.zeros(len(FEATURE_NAMES))
    weights[0] = 1.0
    model = build_model(weights, -2.0, "fraud-test")
    x = np.zeros((3, len(FEATURE_NAMES)))
    x[:, 0] = [0.0, 2.0, 4.0]
    expected = 1 / (1 + np.exp(-(x[:, 0] - 2.0)))
    np.testing.assert_allclose(predict(model, x), expected, rtol=1e-6)


def test_weights_must_match_the_feature_set() -> None:
    with pytest.raises(ValueError, match="weights"):
        build_model(np.zeros(3), 0.0, "fraud-test")
