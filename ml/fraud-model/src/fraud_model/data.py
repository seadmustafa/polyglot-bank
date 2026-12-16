"""Seeded synthetic transfers. The bank has no real fraud labels, so the model learns from these.

Genuine transfers are mostly modest, sent in Istanbul's daytime, often to known payees and close
to the customer's usual amount. Fraud is rarer, larger, sent at any hour, almost always to a new
payee, often in bursts, and far above what the customer usually sends. The two populations
overlap on purpose, so the model has to weigh evidence instead of memorising one rule.
"""

from __future__ import annotations

from dataclasses import dataclass

import numpy as np
import numpy.typing as npt

from fraud_model.features import Transfer, features

FRAUD_RATE = 0.02
EUR_SHARE = 0.25
EUR_PER_TRY = 0.1  # rough scale only, so EUR amounts look like EUR amounts


@dataclass(frozen=True, slots=True)
class Dataset:
    """Model inputs ``x`` (one row per transfer) and labels ``y`` (1 for fraud)."""

    x: npt.NDArray[np.float64]
    y: npt.NDArray[np.int64]


def _transfer(rng: np.random.Generator, fraud: bool) -> Transfer:
    currency = "EUR" if rng.random() < EUR_SHARE else "TRY"
    scale = EUR_PER_TRY if currency == "EUR" else 1.0
    if fraud:
        amount_try = rng.lognormal(mean=np.log(6_000), sigma=1.1)
        utc_hour = rng.uniform(0, 24)
        new_payee = rng.random() < 0.85
        burst = int(rng.poisson(2.0))
        has_history = rng.random() < 0.7
        typical_try = amount_try / np.exp(rng.normal(1.8, 0.9))
    else:
        amount_try = rng.lognormal(mean=np.log(400), sigma=1.0)
        utc_hour = float(np.clip(rng.normal(11.0, 4.0), 0, 23.99))  # 14:00 in Istanbul
        new_payee = rng.random() < 0.25
        burst = int(rng.poisson(0.3))
        has_history = rng.random() < 0.9
        typical_try = amount_try / np.exp(rng.normal(0.0, 0.5))
    amount = max(round(float(amount_try) * scale, 2), 0.01)
    typical = max(float(typical_try) * scale, 0.01) if has_history else None
    return Transfer(
        amount=amount,
        currency=currency,
        utc_hour=float(utc_hour) % 24,
        new_payee=bool(new_payee),
        transfers_last_hour=burst,
        typical_amount=typical,
    )


def generate(size: int, seed: int) -> Dataset:
    """Generates ``size`` transfers. The same seed always gives the same data."""
    if size <= 0:
        raise ValueError("size must be positive")
    rng = np.random.default_rng(seed)
    labels = rng.random(size) < FRAUD_RATE
    rows = [features(_transfer(rng, bool(label))) for label in labels]
    return Dataset(x=np.asarray(rows, dtype=np.float64), y=labels.astype(np.int64))
