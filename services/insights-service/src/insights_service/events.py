"""Ledger events as the read side receives them.

Debezium relays each ledger outbox row to the ``ledger.events`` topic: the payload is the JSON
value, and the outbox ``id``, ``type`` and ``occurred_at`` columns travel as the ``id``,
``eventType`` and ``occurredAt`` headers. Payloads carry ids, amounts and codes only, never
personal data (CONTRIBUTING.md).

Parsing is strict. A payload that does not match its event type can never succeed, so it is a
:class:`PermanentError` and goes straight to the dead-letter topic. Event types the read side
does not know are ignored, so the ledger can add events without breaking this service.
"""

import json
import re
from collections.abc import Callable, Mapping
from dataclasses import dataclass
from datetime import UTC, datetime
from decimal import Decimal, InvalidOperation
from typing import Any
from uuid import UUID

# Retry metadata carried in headers on retry and dead-letter topics (same names as the Go
# notification service, so one runbook covers both).
HEADER_ATTEMPT = "x-attempt"
HEADER_ORIGINAL_TOPIC = "x-original-topic"
HEADER_NOT_BEFORE = "x-not-before"
HEADER_ERROR = "x-error"

_AMOUNT = re.compile(r"^(0|[1-9][0-9]{0,14})(\.[0-9]{1,4})?$")
_CURRENCY = re.compile(r"^[A-Z]{3}$")
_IBAN = re.compile(r"^[A-Z]{2}[0-9]{2}[A-Z0-9]{11,30}$")
FOUR_PLACES = Decimal("0.0001")


class PermanentError(Exception):
    """A failure that a retry cannot fix, such as a malformed payload."""


@dataclass(frozen=True)
class Message:
    """One Kafka record, decoupled from the client library."""

    topic: str
    partition: int
    offset: int
    key: str
    value: bytes
    headers: Mapping[str, str]
    timestamp_ms: int

    def header(self, name: str) -> str:
        """A header value with any JSON string quoting removed."""
        return self.headers.get(name, "").strip('"')

    @property
    def event_id(self) -> str:
        """The outbox row id, or the record's position when the header is missing."""
        return self.header("id") or f"{self.source_topic}/{self.partition}/{self.offset}"

    @property
    def event_type(self) -> str:
        return self.header("eventType")

    @property
    def source_topic(self) -> str:
        """The topic the event was first published to, also on retry and DLQ topics."""
        return self.header(HEADER_ORIGINAL_TOPIC) or self.topic

    @property
    def attempt(self) -> int:
        raw = self.header(HEADER_ATTEMPT)
        return int(raw) if raw.isdigit() and int(raw) > 0 else 1

    @property
    def occurred_at(self) -> datetime:
        """When the ledger wrote the event; the Kafka timestamp if the header is unusable."""
        raw = self.header("occurredAt")
        if raw.isdigit():
            # Debezium may send a number: microseconds since the epoch, or milliseconds.
            value = int(raw)
            seconds = value / 1_000_000 if value > 100_000_000_000_000 else value / 1000
            return datetime.fromtimestamp(seconds, UTC)
        if raw:
            try:
                parsed = datetime.fromisoformat(raw)
            except ValueError:
                parsed = None
            if parsed is not None:
                return parsed if parsed.tzinfo else parsed.replace(tzinfo=UTC)
        return datetime.fromtimestamp(self.timestamp_ms / 1000, UTC)


@dataclass(frozen=True)
class Money:
    amount: Decimal
    currency: str


@dataclass(frozen=True)
class AccountOpened:
    account_id: UUID
    customer_id: UUID
    iban: str
    currency: str


@dataclass(frozen=True)
class FundsDeposited:
    account_id: UUID
    money: Money


@dataclass(frozen=True)
class FundsReserved:
    transfer_id: UUID
    account_id: UUID
    # Events written before Phase 4 carry no amount.
    money: Money | None


@dataclass(frozen=True)
class ReservationCommitted:
    transfer_id: UUID
    source_account_id: UUID
    destination_account_id: UUID
    journal_entry_id: UUID
    money: Money | None


@dataclass(frozen=True)
class ReservationReleased:
    transfer_id: UUID
    account_id: UUID


LedgerEvent = (
    AccountOpened | FundsDeposited | FundsReserved | ReservationCommitted | ReservationReleased
)


def parse(message: Message) -> LedgerEvent | None:
    """The ledger event in message, or None for an event type the read side ignores."""
    parser = _PARSERS.get(message.event_type)
    if parser is None:
        return None
    try:
        payload = json.loads(message.value)
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise PermanentError(f"{message.event_type} payload is not JSON") from exc
    if not isinstance(payload, dict):
        raise PermanentError(f"{message.event_type} payload is not an object")
    return parser(payload)


def _uuid(payload: Mapping[str, Any], name: str) -> UUID:
    value = payload.get(name)
    if not isinstance(value, str):
        raise PermanentError(f"{name} is missing")
    try:
        return UUID(value)
    except ValueError as exc:
        raise PermanentError(f"{name} is not a UUID") from exc


def _money(payload: Mapping[str, Any], *, required: bool) -> Money | None:
    amount: Any = payload.get("amount")
    currency: Any = payload.get("currency")
    if amount is None and currency is None and not required:
        return None
    # The payment service nests money as {"amount": {"amount", "currency"}}; accept both shapes.
    if isinstance(amount, dict):
        amount, currency = amount.get("amount"), amount.get("currency")
    if not isinstance(amount, str) or not _AMOUNT.match(amount):
        raise PermanentError("amount is not a positive decimal with up to four places")
    if not isinstance(currency, str) or not _CURRENCY.match(currency):
        raise PermanentError("currency is not an ISO 4217 code")
    try:
        value = Decimal(amount).quantize(FOUR_PLACES)
    except InvalidOperation as exc:  # pragma: no cover - the pattern already rules this out
        raise PermanentError("amount is not a decimal") from exc
    if value <= 0:
        raise PermanentError("amount must be positive")
    return Money(value, currency)


def _account_opened(payload: Mapping[str, Any]) -> AccountOpened:
    iban, currency = payload.get("iban"), payload.get("currency")
    if not isinstance(iban, str) or not _IBAN.match(iban):
        raise PermanentError("iban is not an IBAN")
    if not isinstance(currency, str) or not _CURRENCY.match(currency):
        raise PermanentError("currency is not an ISO 4217 code")
    return AccountOpened(_uuid(payload, "accountId"), _uuid(payload, "customerId"), iban, currency)


def _funds_deposited(payload: Mapping[str, Any]) -> FundsDeposited:
    money = _money(payload, required=True)
    if money is None:  # pragma: no cover - required=True raises instead
        raise PermanentError("amount is missing")
    return FundsDeposited(_uuid(payload, "accountId"), money)


def _funds_reserved(payload: Mapping[str, Any]) -> FundsReserved:
    return FundsReserved(
        _uuid(payload, "transferId"),
        _uuid(payload, "sourceAccountId"),
        _money(payload, required=False),
    )


def _reservation_committed(payload: Mapping[str, Any]) -> ReservationCommitted:
    return ReservationCommitted(
        _uuid(payload, "transferId"),
        _uuid(payload, "sourceAccountId"),
        _uuid(payload, "destinationAccountId"),
        _uuid(payload, "journalEntryId"),
        _money(payload, required=False),
    )


def _reservation_released(payload: Mapping[str, Any]) -> ReservationReleased:
    return ReservationReleased(_uuid(payload, "transferId"), _uuid(payload, "sourceAccountId"))


_PARSERS: dict[str, Callable[[Mapping[str, Any]], LedgerEvent]] = {
    "AccountOpened": _account_opened,
    "FundsDeposited": _funds_deposited,
    "FundsReserved": _funds_reserved,
    "ReservationCommitted": _reservation_committed,
    "ReservationReleased": _reservation_released,
}
