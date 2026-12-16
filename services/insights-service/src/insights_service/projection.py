"""Applies ledger events to the read model, exactly once per event.

Each event is applied in one transaction together with its inbox row, so a redelivered,
retried or replayed event changes nothing the second time. Events for one account arrive in
order (the record key is the account id), but a retried event can arrive after later events
for the same account, so every write here tolerates being applied out of order.
"""

from datetime import datetime
from uuid import NAMESPACE_URL, UUID, uuid5

from psycopg import AsyncConnection
from psycopg.rows import TupleRow
from psycopg_pool import AsyncConnectionPool

from insights_service.events import (
    AccountOpened,
    FundsDeposited,
    FundsReserved,
    LedgerEvent,
    Message,
    Money,
    ReservationCommitted,
    ReservationReleased,
    parse,
)

# Entry ids are derived from the event, so a re-applied event can never book twice.
_ENTRY_NAMESPACE = uuid5(NAMESPACE_URL, "https://github.com/seadmustafa/polyglot-bank/insights")

Conn = AsyncConnection[TupleRow]


class MissingAmountError(Exception):
    """A commit arrived without an amount before its reservation: a retry can fix this."""


def entry_id(event_id: str, account_id: UUID, direction: str) -> UUID:
    """The stable id of the entry that event_id books on account_id."""
    return uuid5(_ENTRY_NAMESPACE, f"{event_id}/{account_id}/{direction}")


class Projector:
    """Applies one Kafka message to the read model."""

    def __init__(self, pool: AsyncConnectionPool[Conn]) -> None:
        self._pool = pool

    async def handle(self, message: Message) -> None:
        event = parse(message)  # PermanentError for a malformed payload
        async with self._pool.connection() as conn, conn.transaction():
            cursor = await conn.execute(
                """
                INSERT INTO inbox (event_id, topic, event_type) VALUES (%s, %s, %s)
                ON CONFLICT (event_id) DO NOTHING
                """,
                (message.event_id, message.source_topic, message.event_type or "unknown"),
            )
            if cursor.rowcount == 0 or event is None:
                return  # already applied, or an event type the read side ignores
            await _apply(conn, event, message.event_id, message.occurred_at)


async def _apply(conn: Conn, event: LedgerEvent, event_id: str, at: datetime) -> None:
    match event:
        case AccountOpened():
            await conn.execute(
                """
                INSERT INTO accounts (account_id, customer_id, iban, currency, opened_at)
                VALUES (%s, %s, %s, %s, %s) ON CONFLICT (account_id) DO NOTHING
                """,
                (event.account_id, event.customer_id, event.iban, event.currency, at),
            )
        case FundsDeposited():
            await _book(conn, event_id, event.account_id, "IN", event.money, "DEPOSIT", at)
        case FundsReserved():
            await _hold(conn, event.transfer_id, event.account_id, event.money, "ACTIVE", at)
        case ReservationCommitted():
            money = event.money or await _held_money(conn, event.transfer_id)
            if money is None:
                raise MissingAmountError(f"no amount known yet for transfer {event.transfer_id}")
            await _book(
                conn,
                event_id,
                event.source_account_id,
                "OUT",
                money,
                "TRANSFER",
                at,
                transfer_id=event.transfer_id,
                counterparty=event.destination_account_id,
            )
            await _book(
                conn,
                event_id,
                event.destination_account_id,
                "IN",
                money,
                "TRANSFER",
                at,
                transfer_id=event.transfer_id,
                counterparty=event.source_account_id,
            )
            await _hold(conn, event.transfer_id, event.source_account_id, money, "COMMITTED", at)
        case ReservationReleased():
            await _hold(conn, event.transfer_id, event.account_id, None, "RELEASED", at)


async def _book(
    conn: Conn,
    event_id: str,
    account_id: UUID,
    direction: str,
    money: Money,
    category: str,
    at: datetime,
    *,
    transfer_id: UUID | None = None,
    counterparty: UUID | None = None,
) -> None:
    await conn.execute(
        """
        INSERT INTO entries (entry_id, account_id, direction, amount, currency, category,
                             transfer_id, counterparty_account_id, booked_at, event_id)
        VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
        ON CONFLICT (entry_id) DO NOTHING
        """,
        (
            entry_id(event_id, account_id, direction),
            account_id,
            direction,
            money.amount,
            money.currency,
            category,
            transfer_id,
            counterparty,
            at,
            event_id,
        ),
    )


async def _hold(
    conn: Conn, transfer_id: UUID, account_id: UUID, money: Money | None, state: str, at: datetime
) -> None:
    amount = money.amount if money else None
    currency = money.currency if money else None
    if state == "ACTIVE":
        # A reservation never undoes a commit or release that was applied before it.
        await conn.execute(
            """
            INSERT INTO holds (transfer_id, account_id, amount, currency, state, updated_at)
            VALUES (%s, %s, %s, %s, 'ACTIVE', %s)
            ON CONFLICT (transfer_id) DO UPDATE
               SET amount = COALESCE(holds.amount, EXCLUDED.amount),
                   currency = COALESCE(holds.currency, EXCLUDED.currency)
            """,
            (transfer_id, account_id, amount, currency, at),
        )
        return
    await conn.execute(
        """
        INSERT INTO holds (transfer_id, account_id, amount, currency, state, updated_at)
        VALUES (%s, %s, %s, %s, %s, %s)
        ON CONFLICT (transfer_id) DO UPDATE
           SET state = EXCLUDED.state,
               amount = COALESCE(holds.amount, EXCLUDED.amount),
               currency = COALESCE(holds.currency, EXCLUDED.currency),
               updated_at = EXCLUDED.updated_at
        """,
        (transfer_id, account_id, amount, currency, state, at),
    )


async def _held_money(conn: Conn, transfer_id: UUID) -> Money | None:
    cursor = await conn.execute(
        "SELECT amount, currency FROM holds WHERE transfer_id = %s", (transfer_id,)
    )
    row = await cursor.fetchone()
    if row is None or row[0] is None:
        return None
    return Money(row[0], row[1])
