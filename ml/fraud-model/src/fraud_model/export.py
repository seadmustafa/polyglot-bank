"""Builds the ONNX graph fraud-service runs: sigmoid(features · w + b).

Standardisation is folded into ``w`` and ``b``, so the graph has three standard operators
(MatMul, Add, Sigmoid) that every ONNX runtime supports, the pure-Rust one in fraud-service
included. No ``ai.onnx.ml`` operators are used.
"""

from __future__ import annotations

import numpy as np
import numpy.typing as npt
import onnx
from onnx import TensorProto, helper, numpy_helper
from onnx.reference import ReferenceEvaluator

from fraud_model.features import FEATURE_NAMES, FEATURE_VERSION

INPUT_NAME = "features"
OUTPUT_NAME = "fraud_probability"
OPSET = 13
IR_VERSION = 8


def build_model(
    weights: npt.NDArray[np.float64], bias: float, model_version: str
) -> onnx.ModelProto:
    """Returns a checked ONNX model for a logistic regression over ``FEATURE_NAMES``."""
    if weights.shape != (len(FEATURE_NAMES),):
        raise ValueError(f"expected {len(FEATURE_NAMES)} weights, got shape {weights.shape}")
    w = numpy_helper.from_array(weights.astype(np.float32).reshape(-1, 1), name="weights")
    b = numpy_helper.from_array(np.asarray([bias], dtype=np.float32), name="bias")
    graph = helper.make_graph(
        nodes=[
            helper.make_node("MatMul", [INPUT_NAME, "weights"], ["logit_raw"]),
            helper.make_node("Add", ["logit_raw", "bias"], ["logit"]),
            helper.make_node("Sigmoid", ["logit"], [OUTPUT_NAME]),
        ],
        name="fraud_logistic_regression",
        inputs=[
            helper.make_tensor_value_info(
                INPUT_NAME, TensorProto.FLOAT, ["batch", len(FEATURE_NAMES)]
            )
        ],
        outputs=[helper.make_tensor_value_info(OUTPUT_NAME, TensorProto.FLOAT, ["batch", 1])],
        initializer=[w, b],
    )
    model = helper.make_model(
        graph,
        opset_imports=[helper.make_opsetid("", OPSET)],
        producer_name="polyglot-bank-fraud-model",
        producer_version=model_version,
        doc_string="Probability that a transfer is fraud. Inputs: " + ", ".join(FEATURE_NAMES),
    )
    model.ir_version = IR_VERSION
    helper.set_model_props(
        model,
        {
            "model_version": model_version,
            "feature_version": FEATURE_VERSION,
            "feature_names": ",".join(FEATURE_NAMES),
        },
    )
    onnx.checker.check_model(model, full_check=True)
    return model


def predict(model: onnx.ModelProto, x: npt.NDArray[np.float64]) -> npt.NDArray[np.float64]:
    """Runs ``model`` with ONNX's reference runtime and returns one probability per row."""
    session = ReferenceEvaluator(model)
    (out,) = session.run(None, {INPUT_NAME: x.astype(np.float32)})
    return np.asarray(out, dtype=np.float64).reshape(-1)
