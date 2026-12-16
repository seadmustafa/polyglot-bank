"""Resolves the signed-in customer's id from their access token.

The gateway relays the customer's access token. Like the ledger and the notification service
(ADR 0007), this service does not validate the token itself: it asks customer-service for
/v1/me with the same token, so only a token that customer-service accepts sees anything, and
only its own customer's accounts.
"""

from typing import Protocol
from uuid import UUID

import httpx2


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
        try:
            response = await self._client.get(
                "/v1/me", headers={"Authorization": authorization, "Accept": "application/json"}
            )
        except httpx2.HTTPError as exc:
            raise CustomerLookupError("customer-service is unreachable") from exc
        if response.status_code in (401, 403):
            raise UnauthorizedError
        if response.status_code != 200:
            raise CustomerLookupError(f"customer-service answered {response.status_code}")
        try:
            return UUID(response.json()["customerId"])
        except (ValueError, KeyError, TypeError) as exc:
            raise CustomerLookupError("customer-service returned no customer id") from exc
