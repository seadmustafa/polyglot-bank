import json
from datetime import UTC, datetime
from decimal import Decimal
from uuid import uuid4

import pytest
from conftest import ledger_message, opened

from insights_service.events import (
    AccountOpened,
    FundsDeposited,
    FundsReserved,
    Message,
    Money,
    PermanentError,
    ReservationCommitted,
    ReservationReleased,
    parse,
)

IBAN = "TR330009900000000001000001"


def raw(event_type: str, value: bytes, **headers: str) -> Message:
    return Message(
        topic="ledger.events",
        partition=2,
        offset=7,
        key="k",
        value=value,
        headers={"eventType": event_type, **headers},
        timestamp_ms=1_700_000_000_000,
    )


def test_account_opened() -> None:
    account, customer = uuid4(), uuid4()
    event = parse(ledger_message("AccountOpened", opened(account, customer, IBAN)))
    assert event == AccountOpened(account, customer, IBAN, "TRY")


def test_deposit_amount_is_exact() -> None:
    account = uuid4()
    payload = {"accountId": str(account), "amount": "50.10", "currency": "TRY"}
    event = parse(ledger_message("FundsDeposited", payload))
    assert event == FundsDeposited(account, Money(Decimal("50.1000"), "TRY"))


def test_nested_money_is_accepted() -> None:
    account = uuid4()
    payload = {"accountId": str(account), "amount": {"amount": "1.5", "currency": "EUR"}}
    event = parse(ledger_message("FundsDeposited", payload))
    assert event == FundsDeposited(account, Money(Decimal("1.5000"), "EUR"))


def test_reservation_without_amount_is_kept() -> None:
    transfer, source = uuid4(), uuid4()
    payload = {"transferId": str(transfer), "sourceAccountId": str(source)}
    assert parse(ledger_message("FundsReserved", payload)) == FundsReserved(transfer, source, None)


def test_commit_and_release() -> None:
    transfer, source, destination, journal = uuid4(), uuid4(), uuid4(), uuid4()
    committed = {
        "transferId": str(transfer),
        "sourceAccountId": str(source),
        "destinationAccountId": str(destination),
        "journalEntryId": str(journal),
        "amount": "30.0000",
        "currency": "TRY",
    }
    assert parse(ledger_message("ReservationCommitted", committed)) == ReservationCommitted(
        transfer, source, destination, journal, Money(Decimal(30), "TRY")
    )
    released = {"transferId": str(transfer), "sourceAccountId": str(source)}
    assert parse(ledger_message("ReservationReleased", released)) == ReservationReleased(
        transfer, source
    )


def test_unknown_event_type_is_ignored() -> None:
    assert parse(ledger_message("SomethingNew", {"x": 1})) is None


@pytest.mark.parametrize(
    ("event_type", "value"),
    [
        ("FundsDeposited", b"not json"),
        ("FundsDeposited", b"[1, 2]"),
        ("FundsDeposited", b'{"accountId": "nope", "amount": "1", "currency": "TRY"}'),
        ("FundsDeposited", b'{"amount": "1", "currency": "TRY"}'),
        ("FundsDeposited", json.dumps({"accountId": str(uuid4()), "amount": 1}).encode()),
        ("FundsDeposited", json.dumps({"accountId": str(uuid4()), "amount": "-1"}).encode()),
        ("FundsDeposited", json.dumps({"accountId": str(uuid4()), "amount": "0"}).encode()),
        (
            "FundsDeposited",
            json.dumps({"accountId": str(uuid4()), "amount": "1", "currency": "tr"}).encode(),
        ),
        ("FundsDeposited", json.dumps({"accountId": str(uuid4())}).encode()),
        (
            "AccountOpened",
            json.dumps(
                {"accountId": str(uuid4()), "customerId": str(uuid4()), "iban": "x"}
            ).encode(),
        ),
        (
            "AccountOpened",
            json.dumps(
                {"accountId": str(uuid4()), "customerId": str(uuid4()), "iban": IBAN}
            ).encode(),
        ),
    ],
)
def test_malformed_payload_is_permanent(event_type: str, value: bytes) -> None:
    with pytest.raises(PermanentError):
        parse(raw(event_type, value))


def test_headers_and_fallbacks() -> None:
    message = raw("FundsDeposited", b"{}")
    assert message.event_id == "ledger.events/2/7"
    assert message.source_topic == "ledger.events"
    assert message.attempt == 1
    assert message.occurred_at == datetime.fromtimestamp(1_700_000_000, UTC)

    retried = raw(
        "FundsDeposited",
        b"{}",
        id='"abc"',
        **{"x-original-topic": "ledger.events", "x-attempt": "3"},
    )
    assert retried.event_id == "abc"
    assert retried.attempt == 3
    assert raw("FundsDeposited", b"{}", **{"x-attempt": "zero"}).attempt == 1


@pytest.mark.parametrize(
    ("header", "expected"),
    [
        ("2026-12-10T09:00:00Z", datetime(2026, 12, 10, 9, tzinfo=UTC)),
        ("2026-12-10T09:00:00", datetime(2026, 12, 10, 9, tzinfo=UTC)),
        ("1765357200000", datetime(2025, 12, 10, 9, tzinfo=UTC)),
        ("1765357200000000", datetime(2025, 12, 10, 9, tzinfo=UTC)),
        ("garbage", datetime.fromtimestamp(1_700_000_000, UTC)),
    ],
)
def test_occurred_at_formats(header: str, expected: datetime) -> None:
    assert raw("FundsDeposited", b"{}", occurredAt=header).occurred_at == expected
