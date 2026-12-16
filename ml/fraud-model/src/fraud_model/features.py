"""Feature set v1: the contract between this training code and fraud-service.

fraud-service computes exactly these values, in exactly this order, before it calls the ONNX
model. Changing a feature, its order or its formula is a new feature version and a new model.
"""

from __future__ import annotations

import math
from dataclasses import dataclass

FEATURE_VERSION = "features-v1"

FEATURE_NAMES: tuple[str, ...] = (
    "log_amount",
    "is_eur",
    "hour_sin",
    "hour_cos",
    "new_payee",
    "log_velocity_1h",
    "amount_vs_typical",
)

CURRENCIES = ("TRY", "EUR")


@dataclass(frozen=True, slots=True)
class Transfer:
    """What the scorer knows about one transfer at the moment it is submitted.

    ``typical_amount`` is the mean of the customer's earlier transfers in the same currency, or
    ``None`` when there are none. ``transfers_last_hour`` counts the customer's earlier transfers
    submitted in the hour before this one.
    """

    amount: float
    currency: str
    utc_hour: float
    new_payee: bool
    transfers_last_hour: int
    typical_amount: float | None


def features(transfer: Transfer) -> list[float]:
    """Returns the model input for one transfer, in ``FEATURE_NAMES`` order."""
    if transfer.currency not in CURRENCIES:
        raise ValueError(f"unsupported currency {transfer.currency!r}")
    if not math.isfinite(transfer.amount) or transfer.amount <= 0:
        raise ValueError("amount must be positive")
    if not 0 <= transfer.utc_hour < 24:
        raise ValueError("utc_hour must be in [0, 24)")
    if transfer.transfers_last_hour < 0:
        raise ValueError("transfers_last_hour must not be negative")
    angle = 2 * math.pi * transfer.utc_hour / 24
    typical = transfer.typical_amount
    ratio = 0.0 if typical is None else math.log((transfer.amount + 1) / (typical + 1))
    return [
        math.log1p(transfer.amount),
        1.0 if transfer.currency == "EUR" else 0.0,
        math.sin(angle),
        math.cos(angle),
        1.0 if transfer.new_payee else 0.0,
        math.log1p(transfer.transfers_last_hour),
        ratio,
    ]
