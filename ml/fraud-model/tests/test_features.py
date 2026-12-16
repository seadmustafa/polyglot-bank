import math

import pytest

from fraud_model.features import FEATURE_NAMES, Transfer, features


def transfer(**overrides: object) -> Transfer:
    values: dict[str, object] = {
        "amount": 99.0,
        "currency": "TRY",
        "utc_hour": 6.0,
        "new_payee": True,
        "transfers_last_hour": 3,
        "typical_amount": 49.0,
    }
    values.update(overrides)
    return Transfer(**values)  # type: ignore[arg-type]


def test_features_follow_the_published_order_and_formulas() -> None:
    row = features(transfer())
    assert len(row) == len(FEATURE_NAMES)
    named = dict(zip(FEATURE_NAMES, row, strict=True))
    assert named["log_amount"] == pytest.approx(math.log(100))
    assert named["is_eur"] == 0.0
    assert named["hour_sin"] == pytest.approx(1.0)
    assert named["hour_cos"] == pytest.approx(0.0, abs=1e-12)
    assert named["new_payee"] == 1.0
    assert named["log_velocity_1h"] == pytest.approx(math.log(4))
    assert named["amount_vs_typical"] == pytest.approx(math.log(2))


def test_no_history_means_no_amount_signal_and_eur_is_flagged() -> None:
    named = dict(
        zip(
            FEATURE_NAMES,
            features(transfer(currency="EUR", typical_amount=None, new_payee=False)),
            strict=True,
        )
    )
    assert named["amount_vs_typical"] == 0.0
    assert named["is_eur"] == 1.0
    assert named["new_payee"] == 0.0


@pytest.mark.parametrize(
    ("overrides", "message"),
    [
        ({"currency": "USD"}, "unsupported currency"),
        ({"amount": 0.0}, "amount must be positive"),
        ({"amount": math.nan}, "amount must be positive"),
        ({"utc_hour": 24.0}, "utc_hour"),
        ({"transfers_last_hour": -1}, "transfers_last_hour"),
    ],
)
def test_invalid_transfers_are_rejected(overrides: dict[str, object], message: str) -> None:
    with pytest.raises(ValueError, match=message):
        features(transfer(**overrides))
