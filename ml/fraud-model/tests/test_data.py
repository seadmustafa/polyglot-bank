import numpy as np
import pytest

from fraud_model.data import FRAUD_RATE, generate
from fraud_model.features import FEATURE_NAMES


def test_the_same_seed_gives_the_same_data() -> None:
    first, second = generate(2_000, 1), generate(2_000, 1)
    np.testing.assert_array_equal(first.x, second.x)
    np.testing.assert_array_equal(first.y, second.y)
    assert not np.array_equal(first.x, generate(2_000, 2).x)


def test_fraud_is_rare_larger_and_mostly_to_new_payees() -> None:
    data = generate(20_000, 3)
    assert data.x.shape == (20_000, len(FEATURE_NAMES))
    fraud = data.y == 1
    assert fraud.mean() == pytest.approx(FRAUD_RATE, abs=0.005)
    amount, new_payee = FEATURE_NAMES.index("log_amount"), FEATURE_NAMES.index("new_payee")
    try_rows = data.x[:, FEATURE_NAMES.index("is_eur")] == 0
    assert data.x[fraud & try_rows, amount].mean() > data.x[~fraud & try_rows, amount].mean() + 2
    assert data.x[fraud, new_payee].mean() > 0.7
    assert data.x[~fraud, new_payee].mean() < 0.35


def test_size_must_be_positive() -> None:
    with pytest.raises(ValueError, match="size"):
        generate(0, 1)
