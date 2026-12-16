"""Public read API: GET /v1/transactions and GET /v1/statements (contracts/openapi)."""

from datetime import date, timedelta
from decimal import Decimal
from typing import Annotated, Any, Literal, Protocol
from uuid import UUID

from fastapi import APIRouter, Header, Query, Request
from fastapi.responses import JSONResponse

from insights_service.customers import CustomerLookupError, Customers, UnauthorizedError
from insights_service.read_model import (
    Account,
    Entry,
    HistoryQuery,
    InvalidCursorError,
    Page,
    Position,
    Statement,
    day_start,
)

PROBLEM = "application/problem+json"


class Reads(Protocol):
    async def account(self, account_id: UUID, customer_id: UUID) -> Account | None: ...
    async def history(self, query: HistoryQuery) -> Page: ...
    async def statement(self, account: Account, month: str) -> Statement: ...


class ProblemError(Exception):
    """Ends a request with an RFC 9457 problem response."""

    def __init__(self, status: int, title: str, detail: str) -> None:
        super().__init__(detail)
        self.status = status
        self.title = title
        self.detail = detail


def problem_response(request: Request, status: int, title: str, detail: str) -> JSONResponse:
    return JSONResponse(
        {
            "type": "about:blank",
            "title": title,
            "status": status,
            "detail": detail,
            "instance": request.url.path,
        },
        status_code=status,
        media_type=PROBLEM,
    )


def money(amount: Decimal, currency: str) -> dict[str, str]:
    """Money as in the contract: a decimal string with four places, never a float."""
    return {"amount": f"{amount:.4f}", "currency": currency}


def transaction(entry: Entry) -> dict[str, Any]:
    item: dict[str, Any] = {
        "transactionId": str(entry.entry_id),
        "accountId": str(entry.account_id),
        "direction": entry.direction,
        "amount": money(entry.amount, entry.currency),
        "category": entry.category,
        "bookedAt": entry.booked_at.isoformat().replace("+00:00", "Z"),
        "balanceAfter": money(entry.balance_after, entry.currency),
    }
    if entry.transfer_id is not None:
        item["transferId"] = str(entry.transfer_id)
    if entry.counterparty_iban is not None:
        item["counterpartyIban"] = entry.counterparty_iban
    return item


def statement_body(statement: Statement) -> dict[str, Any]:
    currency = statement.account.currency
    return {
        "accountId": str(statement.account.account_id),
        "iban": statement.account.iban,
        "month": statement.month,
        "periodStart": statement.period_start.date().isoformat(),
        "periodEnd": (statement.period_end - timedelta(days=1)).date().isoformat(),
        "openingBalance": money(statement.opening_balance, currency),
        "totalIn": money(statement.total_in, currency),
        "totalOut": money(statement.total_out, currency),
        "closingBalance": money(statement.closing_balance, currency),
        "transactionCount": statement.transaction_count,
    }


def build_router(get_reads: Any, get_customers: Any) -> APIRouter:
    """The API routes; get_reads and get_customers return the dependencies for a request."""
    router = APIRouter()

    async def owned_account(request: Request, authorization: str, account_id: UUID) -> Account:
        reads: Reads | None = get_reads(request)
        customers: Customers = get_customers(request)
        if not authorization.startswith("Bearer "):
            raise ProblemError(401, "Unauthorized", "Sign in to see your transactions.")
        if reads is None:
            raise ProblemError(503, "Service Unavailable", "History is unavailable; try again.")
        try:
            customer_id = await customers.customer_id(authorization)
        except UnauthorizedError as exc:
            raise ProblemError(401, "Unauthorized", "Sign in to see your transactions.") from exc
        except CustomerLookupError as exc:
            raise ProblemError(503, "Service Unavailable", "History is unavailable.") from exc
        account = await reads.account(account_id, customer_id)
        if account is None:
            # The same answer for "not yours" and "does not exist", so ids cannot be probed.
            raise ProblemError(404, "Not Found", "No account with this id.")
        return account

    @router.get("/v1/transactions")
    async def list_transactions(
        request: Request,
        account_id: Annotated[UUID, Query(alias="accountId")],
        authorization: Annotated[str, Header()] = "",
        since: Annotated[date | None, Query(alias="from")] = None,
        until: Annotated[date | None, Query(alias="to")] = None,
        direction: Literal["IN", "OUT"] | None = None,
        cursor: Annotated[str | None, Query(max_length=200, pattern=r"^[A-Za-z0-9_-]+$")] = None,
        limit: Annotated[int, Query(ge=1, le=100)] = 25,
    ) -> JSONResponse:
        if since is not None and until is not None and since > until:
            raise ProblemError(400, "Bad Request", "from must not be after to.")
        try:
            after = Position.decode(cursor) if cursor else None
        except InvalidCursorError as exc:
            raise ProblemError(400, "Bad Request", "cursor is not valid.") from exc
        account = await owned_account(request, authorization, account_id)
        reads: Reads = get_reads(request)
        page = await reads.history(
            HistoryQuery(
                account_id=account.account_id,
                since=day_start(since) if since else None,
                until=day_start(until + timedelta(days=1)) if until and until < date.max else None,
                direction=direction,
                after=after,
                limit=limit,
            )
        )
        body: dict[str, Any] = {"items": [transaction(entry) for entry in page.entries]}
        if page.next_cursor:
            body["nextCursor"] = page.next_cursor
        return JSONResponse(body)

    @router.get("/v1/statements")
    async def get_statement(
        request: Request,
        account_id: Annotated[UUID, Query(alias="accountId")],
        month: Annotated[str, Query(pattern=r"^20[0-9]{2}-(0[1-9]|1[0-2])$")],
        authorization: Annotated[str, Header()] = "",
    ) -> JSONResponse:
        account = await owned_account(request, authorization, account_id)
        reads: Reads = get_reads(request)
        return JSONResponse(statement_body(await reads.statement(account, month)))

    return router
