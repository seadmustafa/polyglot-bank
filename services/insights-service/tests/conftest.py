import json
import os
from collections.abc import AsyncIterator
from datetime import UTC, datetime
from typing import Any
from uuid import UUID, uuid4

import pytest
from psycopg import AsyncConnection
from psycopg.rows import TupleRow
from psycopg_pool import AsyncConnectionPool

from insights_service.db import migrate, open_pool
from insights_service.events import Message

# Store tests run against a real PostgreSQL when this is set (CI starts one); otherwise skip.
TEST_DSN = os.environ.get("INSIGHTS_TEST_DSN", "")


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


@pytest.fixture
async def pool() -> AsyncIterator[AsyncConnectionPool[AsyncConnection[TupleRow]]]:
    if not TEST_DSN:
        pytest.skip("INSIGHTS_TEST_DSN is not set")
    pool = await open_pool(TEST_DSN, 4)
    async with pool.connection() as conn:
        await conn.execute("DROP SCHEMA public CASCADE")
        await conn.execute("CREATE SCHEMA public")
    await migrate(pool)
    yield pool
    await pool.close()


def ledger_message(
    event_type: str,
    payload: dict[str, Any],
    *,
    event_id: str | None = None,
    at: datetime | None = None,
    headers: dict[str, str] | None = None,
    offset: int = 0,
) -> Message:
    occurred = (at or datetime(2026, 12, 10, 9, 0, tzinfo=UTC)).isoformat()
    all_headers = {"id": event_id or str(uuid4()), "eventType": event_type, "occurredAt": occurred}
    all_headers.update(headers or {})
    return Message(
        topic="ledger.events",
        partition=0,
        offset=offset,
        key=str(payload.get("accountId") or payload.get("sourceAccountId") or ""),
        value=json.dumps(payload).encode(),
        headers=all_headers,
        timestamp_ms=1_765_357_200_000,
    )


def opened(account: UUID, customer: UUID, iban: str, currency: str = "TRY") -> dict[str, Any]:
    return {
        "accountId": str(account),
        "customerId": str(customer),
        "iban": iban,
        "currency": currency,
    }
