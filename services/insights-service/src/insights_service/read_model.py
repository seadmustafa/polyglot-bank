"""Queries on the read model: transaction history and monthly statements."""

import base64
import binascii
import json
from dataclasses import dataclass
from datetime import UTC, date, datetime, time
from decimal import Decimal
from uuid import UUID

from psycopg import AsyncConnection, sql
from psycopg.rows import TupleRow
from psycopg_pool import AsyncConnectionPool

Conn = AsyncConnection[TupleRow]


class InvalidCursorError(ValueError):
    """The cursor was not issued by this service."""


@dataclass(frozen=True)
class Account:
    account_id: UUID
    iban: str
    currency: str


@dataclass(frozen=True)
class Position:
    """Where a page ends: the last entry's booking time and sequence number."""

    booked_at: datetime
    seq: int

    def encode(self) -> str:
        raw = json.dumps({"b": self.booked_at.isoformat(), "s": self.seq}).encode()
        return base64.urlsafe_b64encode(raw).decode().rstrip("=")

    @staticmethod
    def decode(cursor: str) -> "Position":
        try:
            raw = base64.urlsafe_b64decode(cursor + "=" * (-len(cursor) % 4))
            data = json.loads(raw)
            booked_at = datetime.fromisoformat(data["b"])
            seq = data["s"]
        except (binascii.Error, ValueError, KeyError, TypeError) as exc:
            raise InvalidCursorError("cursor is not valid") from exc
        if not isinstance(seq, int) or isinstance(seq, bool) or booked_at.tzinfo is None:
            raise InvalidCursorError("cursor is not valid")
        return Position(booked_at, seq)


@dataclass(frozen=True)
class Entry:
    entry_id: UUID
    account_id: UUID
    direction: str
    amount: Decimal
    currency: str
    category: str
    transfer_id: UUID | None
    counterparty_iban: str | None
    booked_at: datetime
    balance_after: Decimal
    position: Position


@dataclass(frozen=True)
class Page:
    entries: list[Entry]
    next_cursor: str | None


@dataclass(frozen=True)
class HistoryQuery:
    account_id: UUID
    since: datetime | None = None
    until: datetime | None = None
    direction: str | None = None
    after: Position | None = None
    limit: int = 25


@dataclass(frozen=True)
class Statement:
    account: Account
    month: str
    period_start: datetime
    # Exclusive: the first instant of the next month.
    period_end: datetime
    opening_balance: Decimal
    total_in: Decimal
    total_out: Decimal
    closing_balance: Decimal
    transaction_count: int


def day_start(day: date) -> datetime:
    """Midnight UTC at the start of day; statements and filters use UTC days."""
    return datetime.combine(day, time.min, tzinfo=UTC)


def month_bounds(month: str) -> tuple[datetime, datetime]:
    """The first instant of month (YYYY-MM) and of the month after, in UTC."""
    year, number = (int(part) for part in month.split("-"))
    start = datetime(year, number, 1, tzinfo=UTC)
    end = datetime(year + 1, 1, 1, tzinfo=UTC) if number == 12 else start.replace(month=number + 1)
    return start, end


class ReadModel:
    """Read-only queries. Callers check ownership with :meth:`account` first."""

    def __init__(self, pool: AsyncConnectionPool[Conn]) -> None:
        self._pool = pool

    async def account(self, account_id: UUID, customer_id: UUID) -> Account | None:
        """The account, if it exists and belongs to customer_id."""
        async with self._pool.connection() as conn:
            cursor = await conn.execute(
                "SELECT iban, currency FROM accounts WHERE account_id = %s AND customer_id = %s",
                (account_id, customer_id),
            )
            row = await cursor.fetchone()
        return Account(account_id, row[0], row[1]) if row else None

    async def history(self, query: HistoryQuery) -> Page:
        """One page of the account's entries, newest first, with the balance after each."""
        filters = [sql.SQL("TRUE")]
        params: dict[str, object] = {"account": query.account_id, "limit": query.limit + 1}
        if query.since is not None:
            filters.append(sql.SQL("l.booked_at >= %(since)s"))
            params["since"] = query.since
        if query.until is not None:
            filters.append(sql.SQL("l.booked_at < %(until)s"))
            params["until"] = query.until
        if query.direction is not None:
            filters.append(sql.SQL("l.direction = %(direction)s"))
            params["direction"] = query.direction
        if query.after is not None:
            filters.append(sql.SQL("(l.booked_at, l.seq) < (%(after_at)s, %(after_seq)s)"))
            params["after_at"] = query.after.booked_at
            params["after_seq"] = query.after.seq
        statement = sql.SQL(
            """
            WITH l AS (
                SELECT e.*,
                       SUM(CASE WHEN e.direction = 'IN' THEN e.amount ELSE -e.amount END)
                           OVER (ORDER BY e.booked_at, e.seq) AS balance_after
                FROM entries e
                WHERE e.account_id = %(account)s
            )
            SELECT l.entry_id, l.account_id, l.direction, l.amount, l.currency, l.category,
                   l.transfer_id, c.iban, l.booked_at, l.balance_after, l.seq
            FROM l LEFT JOIN accounts c ON c.account_id = l.counterparty_account_id
            WHERE {filters}
            ORDER BY l.booked_at DESC, l.seq DESC
            LIMIT %(limit)s
            """
        ).format(filters=sql.SQL(" AND ").join(filters))
        async with self._pool.connection() as conn:
            cursor = await conn.execute(statement, params)
            rows = await cursor.fetchall()
        entries = [
            Entry(
                entry_id=row[0],
                account_id=row[1],
                direction=row[2],
                amount=row[3],
                currency=row[4],
                category=row[5],
                transfer_id=row[6],
                counterparty_iban=row[7],
                booked_at=row[8],
                balance_after=row[9],
                position=Position(row[8], row[10]),
            )
            for row in rows
        ]
        if len(entries) > query.limit:
            entries = entries[: query.limit]
            return Page(entries, entries[-1].position.encode())
        return Page(entries, None)

    async def statement(self, account: Account, month: str) -> Statement:
        """Opening and closing balance and the month's totals, from booked entries."""
        start, end = month_bounds(month)
        async with self._pool.connection() as conn:
            cursor = await conn.execute(
                """
                SELECT
                  COALESCE(SUM(CASE WHEN booked_at < %(start)s THEN
                      CASE WHEN direction = 'IN' THEN amount ELSE -amount END END), 0),
                  COALESCE(SUM(amount) FILTER (
                      WHERE booked_at >= %(start)s AND direction = 'IN'), 0),
                  COALESCE(SUM(amount) FILTER (
                      WHERE booked_at >= %(start)s AND direction = 'OUT'), 0),
                  COUNT(*) FILTER (WHERE booked_at >= %(start)s)
                FROM entries
                WHERE account_id = %(account)s AND booked_at < %(end)s
                """,
                {"account": account.account_id, "start": start, "end": end},
            )
            row = await cursor.fetchone()
        if row is None:  # pragma: no cover - an aggregate always returns one row
            raise RuntimeError("statement query returned no row")
        opening, total_in, total_out, count = row
        return Statement(
            account=account,
            month=month,
            period_start=start,
            period_end=end,
            opening_balance=Decimal(opening),
            total_in=Decimal(total_in),
            total_out=Decimal(total_out),
            closing_balance=Decimal(opening) + Decimal(total_in) - Decimal(total_out),
            transaction_count=int(count),
        )
