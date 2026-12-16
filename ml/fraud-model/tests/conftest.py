from pathlib import Path

import pytest

COMMITTED = Path(__file__).resolve().parents[3] / "services" / "fraud-service" / "models"


@pytest.fixture(scope="session")
def committed_models() -> Path:
    """The model fraud-service ships, as committed."""
    return COMMITTED
