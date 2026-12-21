"""The consumer half of contracts/consumers/insights-service.json.

Every example there must parse into the event it names. The producer half runs in the
end-to-end job (scripts/verify-contracts.py), against the events the ledger actually published.
"""

import json
from pathlib import Path
from typing import Any

import pytest

from insights_service.events import Message, parse

ACCOUNT_ID = "1b2c3d4e-5f6a-4b7c-8d9e-0f1a2b3c4d5e"
CONTRACT = Path(__file__).resolve().parents[3] / "contracts" / "consumers" / "insights-service.json"
MESSAGES: list[dict[str, Any]] = json.loads(CONTRACT.read_text(encoding="utf-8"))["messages"]


@pytest.mark.parametrize("message", MESSAGES, ids=[m["eventType"] for m in MESSAGES])
def test_every_contracted_example_parses(message: dict[str, Any]) -> None:
    record = Message(
        topic=message["topic"],
        partition=0,
        offset=0,
        key=ACCOUNT_ID,
        value=json.dumps(message["example"]).encode(),
        headers={"eventType": message["eventType"]},
        timestamp_ms=0,
    )
    event = parse(record)
    assert event is not None
    assert type(event).__name__ == message["eventType"]
