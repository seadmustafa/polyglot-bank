"""Projection and queries against a real PostgreSQL (skipped without INSIGHTS_TEST_DSN)."""

from datetime import UTC, datetime, timedelta
from decimal import Decimal
from uuid import UUID, uuid4

import pytest
from conftest import ledger_message, opened
from psycopg import AsyncConnection
from psycopg.rows import TupleRow
from psycopg_pool import AsyncConnectionPool

from insights_service.db import migrate, migration_scripts
from insights_service.events import PermanentError
from insights_service.projection import MissingAmountError, Projector
from insights_service.read_model import HistoryQuery, Position, ReadModel

Pool = AsyncConnectionPool[AsyncConnection[TupleRow]]
pytestmark = pytest.mark.anyio

DAY = datetime(2026, 12, 10, 9, 0, tzinfo=UTC)
IBAN_A = "TR330009900000000001000001"
IBAN_B = "TR330009900000000001000002"


async def scalar(pool: Pool, query: str, *params: object) -> object:
    async with pool.connection() as conn:
        cursor = await conn.execute(query.encode(), params)
        row = await cursor.fetchone()
    return row[0] if row else None


class Bank:
    """Writes ledger events the way the ledger service does, through the projector."""

    def __init__(self, pool: Pool) -> None:
        self.projector = Projector(pool)
        self.customer = uuid4()
        self.a, self.b = uuid4(), uuid4()

    async def open_accounts(self) -> None:
        await self.projector.handle(
            ledger_message("AccountOpened", opened(self.a, self.customer, IBAN_A), at=DAY)
        )
        await self.projector.handle(
            ledger_message("AccountOpened", opened(self.b, self.customer, IBAN_B), at=DAY)
        )

    async def deposit(self, account: UUID, amount: str, at: datetime) -> str:
        event_id = str(uuid4())
        payload = {"accountId": str(account), "amount": amount, "currency": "TRY"}
        await self.projector.handle(
            ledger_message("FundsDeposited", payload, event_id=event_id, at=at)
        )
        return event_id

    async def reserve(self, transfer: UUID, amount: str | None, at: datetime) -> None:
        payload: dict[str, object] = {"transferId": str(transfer), "sourceAccountId": str(self.a)}
        if amount:
            payload |= {"amount": amount, "currency": "TRY"}
        await self.projector.handle(ledger_message("FundsReserved", payload, at=at))

    async def commit(self, transfer: UUID, amount: str | None, at: datetime) -> None:
        payload: dict[str, object] = {
            "transferId": str(transfer),
            "sourceAccountId": str(self.a),
            "destinationAccountId": str(self.b),
            "journalEntryId": str(uuid4()),
        }
        if amount:
            payload |= {"amount": amount, "currency": "TRY"}
        await self.projector.handle(ledger_message("ReservationCommitted", payload, at=at))

    async def release(self, transfer: UUID, at: datetime) -> None:
        payload = {"transferId": str(transfer), "sourceAccountId": str(self.a)}
        await self.projector.handle(ledger_message("ReservationReleased", payload, at=at))


async def balance(pool: Pool, account: UUID) -> Decimal:
    value = await scalar(
        pool,
        "SELECT COALESCE(SUM(CASE WHEN direction = 'IN' THEN amount ELSE -amount END), 0) "
        "FROM entries WHERE account_id = %s",
        account,
    )
    assert isinstance(value, Decimal)
    return value


async def test_migrations_are_applied_once(pool: Pool) -> None:
    assert await migrate(pool) == []
    versions = [version for version, _ in migration_scripts()]
    assert await scalar(pool, "SELECT count(*) FROM schema_migrations") == len(versions)


async def test_deposit_and_transfer_match_the_ledger(pool: Pool) -> None:
    bank = Bank(pool)
    await bank.open_accounts()
    await bank.deposit(bank.a, "50.00", DAY)
    transfer = uuid4()
    await bank.reserve(transfer, "20.00", DAY + timedelta(minutes=1))
    assert await scalar(pool, "SELECT state FROM holds WHERE transfer_id = %s", transfer) == (
        "ACTIVE"
    )
    await bank.commit(transfer, "20.00", DAY + timedelta(minutes=2))

    assert await balance(pool, bank.a) == Decimal("30.0000")
    assert await balance(pool, bank.b) == Decimal("20.0000")
    assert await scalar(pool, "SELECT state FROM holds WHERE transfer_id = %s", transfer) == (
        "COMMITTED"
    )

    reads = ReadModel(pool)
    account = await reads.account(bank.a, bank.customer)
    assert account is not None
    assert account.iban == IBAN_A
    assert await reads.account(bank.a, uuid4()) is None

    page = await reads.history(HistoryQuery(bank.a))
    assert [(e.direction, e.amount, e.balance_after) for e in page.entries] == [
        ("OUT", Decimal("20.0000"), Decimal("30.0000")),
        ("IN", Decimal("50.0000"), Decimal("50.0000")),
    ]
    assert page.entries[0].counterparty_iban == IBAN_B
    assert page.entries[0].transfer_id == transfer
    assert page.entries[1].category == "DEPOSIT"
    assert page.next_cursor is None

    incoming = await reads.history(HistoryQuery(bank.b))
    assert incoming.entries[0].counterparty_iban == IBAN_A
    assert incoming.entries[0].direction == "IN"


async def test_redelivered_event_is_applied_once(pool: Pool) -> None:
    bank = Bank(pool)
    await bank.open_accounts()
    payload = {"accountId": str(bank.a), "amount": "10", "currency": "TRY"}
    message = ledger_message("FundsDeposited", payload, at=DAY)
    await bank.projector.handle(message)
    await bank.projector.handle(message)
    assert await balance(pool, bank.a) == Decimal(10)


async def test_unknown_event_is_recorded_and_ignored(pool: Pool) -> None:
    bank = Bank(pool)
    await bank.projector.handle(ledger_message("AccountFrozen", {"accountId": str(bank.a)}))
    assert await scalar(pool, "SELECT event_type FROM inbox") == "AccountFrozen"


async def test_malformed_event_changes_nothing(pool: Pool) -> None:
    bank = Bank(pool)
    with pytest.raises(PermanentError):
        await bank.projector.handle(ledger_message("FundsDeposited", {"accountId": "x"}))
    assert await scalar(pool, "SELECT count(*) FROM inbox") == 0


async def test_old_commit_without_amount_uses_the_hold(pool: Pool) -> None:
    bank = Bank(pool)
    await bank.deposit(bank.a, "40", DAY)
    transfer = uuid4()
    await bank.reserve(transfer, "15", DAY)
    await bank.commit(transfer, None, DAY)
    assert await balance(pool, bank.a) == Decimal(25)
    assert await balance(pool, bank.b) == Decimal(15)


async def test_commit_without_any_amount_is_retried(pool: Pool) -> None:
    bank = Bank(pool)
    transfer = uuid4()
    with pytest.raises(MissingAmountError):
        await bank.commit(transfer, None, DAY)
    # Nothing was recorded, so the retry applies it in full once the amount is known.
    assert await scalar(pool, "SELECT count(*) FROM inbox") == 0
    await bank.reserve(transfer, "5", DAY)
    await bank.commit(transfer, None, DAY)
    assert await balance(pool, bank.b) == Decimal(5)


async def test_retried_reservation_never_reopens_a_hold(pool: Pool) -> None:
    bank = Bank(pool)
    released, committed = uuid4(), uuid4()
    await bank.release(released, DAY)
    await bank.reserve(released, "7", DAY)
    await bank.commit(committed, "3", DAY)
    await bank.reserve(committed, "3", DAY)
    rows = await scalar(
        pool,
        "SELECT string_agg(state || ':' || amount, ',' ORDER BY state) FROM holds",
    )
    assert rows == "COMMITTED:3.0000,RELEASED:7.0000"


async def test_history_filters_and_pages(pool: Pool) -> None:
    bank = Bank(pool)
    await bank.open_accounts()
    for day in range(1, 6):
        await bank.deposit(bank.a, str(day), datetime(2026, 11, 28, tzinfo=UTC) + timedelta(day))
    reads = ReadModel(pool)

    first = await reads.history(HistoryQuery(bank.a, limit=2))
    assert [e.amount for e in first.entries] == [Decimal(5), Decimal(4)]
    assert first.entries[0].balance_after == Decimal(15)
    assert first.next_cursor is not None
    second = await reads.history(
        HistoryQuery(bank.a, after=Position.decode(first.next_cursor), limit=2)
    )
    assert [e.amount for e in second.entries] == [Decimal(3), Decimal(2)]

    december = await reads.history(
        HistoryQuery(
            bank.a,
            since=datetime(2026, 12, 1, tzinfo=UTC),
            until=datetime(2026, 12, 3, tzinfo=UTC),
            direction="IN",
        )
    )
    assert [e.amount for e in december.entries] == [Decimal(4), Decimal(3)]
    outgoing = await reads.history(HistoryQuery(bank.a, direction="OUT"))
    assert outgoing.entries == []


async def test_statement_for_a_month(pool: Pool) -> None:
    bank = Bank(pool)
    await bank.open_accounts()
    await bank.deposit(bank.a, "100", datetime(2026, 11, 30, 23, 59, tzinfo=UTC))
    await bank.deposit(bank.a, "40", datetime(2026, 12, 1, tzinfo=UTC))
    transfer = uuid4()
    await bank.reserve(transfer, "25", datetime(2026, 12, 15, tzinfo=UTC))
    await bank.commit(transfer, "25", datetime(2026, 12, 15, tzinfo=UTC))
    await bank.deposit(bank.a, "1", datetime(2027, 1, 1, tzinfo=UTC))

    reads = ReadModel(pool)
    account = await reads.account(bank.a, bank.customer)
    assert account is not None
    december = await reads.statement(account, "2026-12")
    assert december.opening_balance == Decimal(100)
    assert december.total_in == Decimal(40)
    assert december.total_out == Decimal(25)
    assert december.closing_balance == Decimal(115)
    assert december.transaction_count == 2
    assert december.period_end == datetime(2027, 1, 1, tzinfo=UTC)

    empty = await reads.statement(account, "2026-10")
    assert (empty.opening_balance, empty.closing_balance, empty.transaction_count) == (0, 0, 0)
