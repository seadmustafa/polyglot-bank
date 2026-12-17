"""Resolves the signed-in customer's id from their access token.

The gateway relays the customer's access token. Like the ledger and the notification service
(ADR 0007), this service does not validate the token itself: it asks customer-service for
/v1/me with the same token, so only a token that customer-service accepts sees anything, and
only its own customer's accounts.
"""

from typing import Protocol
from uuid import UUID

import httpx2
from opentelemetry.trace import SpanKind, Status, StatusCode

from insights_service import telemetry


class UnauthorizedError(Exception):
    """customer-service did not accept the token."""


class CustomerLookupError(Exception):
    """customer-service could not answer."""


class Customers(Protocol):
    async def customer_id(self, authorization: str) -> UUID: ...


class CustomerService:
    """Calls GET /v1/me on customer-service with the caller's own Authorization header."""

    def __init__(self, client: httpx2.AsyncClient) -> None:
        # The base URL is fixed configuration; only the caller's own token is forwarded.
        self._client = client

    async def customer_id(self, authorization: str) -> UUID:
        with telemetry.tracer().start_as_current_span(
            "GET /v1/me",
            kind=SpanKind.CLIENT,
            attributes={"http.request.method": "GET", "peer.service": "customer-service"},
        ) as span:
            headers = {"Authorization": authorization, "Accept": "application/json"}
            telemetry.inject(headers)
            try:
                response = await self._client.get("/v1/me", headers=headers)
            except httpx2.HTTPError as exc:
                span.set_status(Status(StatusCode.ERROR, "customer-service is unreachable"))
                raise CustomerLookupError("customer-service is unreachable") from exc
            span.set_attribute("http.response.status_code", response.status_code)
            if response.status_code >= 500:
                span.set_status(Status(StatusCode.ERROR))
        if response.status_code in (401, 403):
            raise UnauthorizedError
        if response.status_code != 200:
            raise CustomerLookupError(f"customer-service answered {response.status_code}")
        try:
            return UUID(response.json()["customerId"])
        except (ValueError, KeyError, TypeError) as exc:
            raise CustomerLookupError("customer-service returned no customer id") from exc
