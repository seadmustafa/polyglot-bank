from collections.abc import Awaitable, Callable, Iterator
from dataclasses import dataclass, field
from datetime import UTC, datetime
from decimal import Decimal
from uuid import UUID, uuid4

import pytest
from fastapi.testclient import TestClient

from insights_service.api import Reads
from insights_service.customers import CustomerLookupError, UnauthorizedError
from insights_service.main import SECURITY_HEADERS, create_app
from insights_service.read_model import (
    Account,
    Entry,
    HistoryQuery,
    Page,
    Position,
    Statement,
    month_bounds,
)
from insights_service.settings import Settings

CUSTOMER = uuid4()
ACCOUNT = Account(uuid4(), "TR330009900000000001000001", "TRY")
AT = datetime(2026, 12, 10, 9, 30, tzinfo=UTC)
AUTH = {"Authorization": "Bearer token"}


@dataclass
class FakeCustomers:
    error: Exception | None = None

    async def customer_id(self, authorization: str) -> UUID:
        if self.error:
            raise self.error
        assert authorization == "Bearer token"
        return CUSTOMER


@dataclass
class FakeReads:
    page: Page = field(default_factory=lambda: Page([], None))
    queries: list[HistoryQuery] = field(default_factory=list)

    async def account(self, account_id: UUID, customer_id: UUID) -> Account | None:
        if account_id == ACCOUNT.account_id and customer_id == CUSTOMER:
            return ACCOUNT
        return None

    async def history(self, query: HistoryQuery) -> Page:
        self.queries.append(query)
        return self.page

    async def statement(self, account: Account, month: str) -> Statement:
        start, end = month_bounds(month)
        return Statement(
            account, month, start, end, Decimal(10), Decimal(50), Decimal(20), Decimal(40), 3
        )


def starter(reads: Reads | None) -> Callable[[Settings], Awaitable[tuple[Reads | None, object]]]:
    async def start(_settings: Settings) -> tuple[Reads | None, object]:
        async def stop() -> None:
            return None

        return reads, stop

    return start


def client_for(reads: Reads | None, customers: FakeCustomers | None = None) -> TestClient:
    app = create_app(
        Settings(),
        customers=customers or FakeCustomers(),
        starter=starter(reads),  # type: ignore[arg-type]
    )
    return TestClient(app)


@pytest.fixture
def reads() -> FakeReads:
    return FakeReads()


@pytest.fixture
def client(reads: FakeReads) -> Iterator[TestClient]:
    with client_for(reads) as test_client:
        yield test_client


def entry(direction: str = "OUT", counterparty: str | None = "TR330009900000000001000002") -> Entry:
    return Entry(
        entry_id=uuid4(),
        account_id=ACCOUNT.account_id,
        direction=direction,
        amount=Decimal("20.0000"),
        currency="TRY",
        category="TRANSFER" if counterparty else "DEPOSIT",
        transfer_id=uuid4() if counterparty else None,
        counterparty_iban=counterparty,
        booked_at=AT,
        balance_after=Decimal("30.0000"),
        position=Position(AT, 7),
    )


def test_history_page(client: TestClient, reads: FakeReads) -> None:
    transfer, deposit = entry(), entry("IN", None)
    reads.page = Page([transfer, deposit], "next-page")
    response = client.get(f"/v1/transactions?accountId={ACCOUNT.account_id}", headers=AUTH)
    assert response.status_code == 200
    for name, value in SECURITY_HEADERS.items():
        assert response.headers[name] == value
    body = response.json()
    assert body["nextCursor"] == "next-page"
    assert body["items"][0] == {
        "transactionId": str(transfer.entry_id),
        "accountId": str(ACCOUNT.account_id),
        "transferId": str(transfer.transfer_id),
        "direction": "OUT",
        "amount": {"amount": "20.0000", "currency": "TRY"},
        "counterpartyIban": "TR330009900000000001000002",
        "category": "TRANSFER",
        "bookedAt": "2026-12-10T09:30:00Z",
        "balanceAfter": {"amount": "30.0000", "currency": "TRY"},
    }
    assert "transferId" not in body["items"][1]
    assert "counterpartyIban" not in body["items"][1]
    assert reads.queries[0] == HistoryQuery(ACCOUNT.account_id)


def test_history_filters(client: TestClient, reads: FakeReads) -> None:
    cursor = Position(AT, 9).encode()
    response = client.get(
        "/v1/transactions",
        params={
            "accountId": str(ACCOUNT.account_id),
            "from": "2026-12-01",
            "to": "2026-12-31",
            "direction": "IN",
            "cursor": cursor,
            "limit": 5,
        },
        headers=AUTH,
    )
    assert response.status_code == 200
    assert response.json() == {"items": []}
    assert reads.queries[0] == HistoryQuery(
        ACCOUNT.account_id,
        since=datetime(2026, 12, 1, tzinfo=UTC),
        until=datetime(2027, 1, 1, tzinfo=UTC),
        direction="IN",
        after=Position(AT, 9),
        limit=5,
    )


@pytest.mark.parametrize(
    "query",
    [
        "",
        "accountId=nope",
        "limit=0",
        "limit=101",
        "direction=SIDEWAYS",
        "from=2026-13-01",
        "from=2026-12-02&to=2026-12-01",
        "cursor=bad%21",
        "cursor=bm90LWpzb24",
    ],
)
def test_history_bad_requests(client: TestClient, query: str) -> None:
    account = "" if "accountId" in query or not query else f"accountId={ACCOUNT.account_id}&"
    response = client.get(f"/v1/transactions?{account}{query}", headers=AUTH)
    assert response.status_code == 400
    assert response.headers["content-type"] == "application/problem+json"
    assert response.json()["status"] == 400


def test_far_future_to_is_open_ended(client: TestClient, reads: FakeReads) -> None:
    response = client.get(
        f"/v1/transactions?accountId={ACCOUNT.account_id}&to=9999-12-31", headers=AUTH
    )
    assert response.status_code == 200
    assert reads.queries[0].until is None


def test_someone_elses_account_is_not_found(client: TestClient) -> None:
    response = client.get(f"/v1/transactions?accountId={uuid4()}", headers=AUTH)
    assert response.status_code == 404
    assert response.json()["detail"] == "No account with this id."


def test_missing_token_is_unauthorized(client: TestClient) -> None:
    response = client.get(f"/v1/transactions?accountId={ACCOUNT.account_id}")
    assert response.status_code == 401


@pytest.mark.parametrize(
    ("error", "status"),
    [(UnauthorizedError(), 401), (CustomerLookupError("down"), 503)],
)
def test_customer_lookup_failures(error: Exception, status: int) -> None:
    with client_for(FakeReads(), FakeCustomers(error)) as client:
        response = client.get(f"/v1/transactions?accountId={ACCOUNT.account_id}", headers=AUTH)
    assert response.status_code == status


def test_without_database_answers_503() -> None:
    with client_for(None) as client:
        response = client.get(f"/v1/statements?accountId={ACCOUNT.account_id}&month=2026-12")
        assert response.status_code == 401
        response = client.get(
            f"/v1/statements?accountId={ACCOUNT.account_id}&month=2026-12", headers=AUTH
        )
    assert response.status_code == 503


def test_statement(client: TestClient) -> None:
    response = client.get(
        f"/v1/statements?accountId={ACCOUNT.account_id}&month=2026-02", headers=AUTH
    )
    assert response.status_code == 200
    assert response.json() == {
        "accountId": str(ACCOUNT.account_id),
        "iban": ACCOUNT.iban,
        "month": "2026-02",
        "periodStart": "2026-02-01",
        "periodEnd": "2026-02-28",
        "openingBalance": {"amount": "10.0000", "currency": "TRY"},
        "totalIn": {"amount": "50.0000", "currency": "TRY"},
        "totalOut": {"amount": "20.0000", "currency": "TRY"},
        "closingBalance": {"amount": "40.0000", "currency": "TRY"},
        "transactionCount": 3,
    }


@pytest.mark.parametrize("month", ["2026-00", "2026-13", "1999-12", "26-12", ""])
def test_statement_bad_month(client: TestClient, month: str) -> None:
    response = client.get(
        f"/v1/statements?accountId={ACCOUNT.account_id}&month={month}", headers=AUTH
    )
    assert response.status_code == 400
