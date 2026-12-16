from uuid import uuid4

import httpx2
import pytest

from insights_service.customers import CustomerLookupError, CustomerService, UnauthorizedError


def service(handler: object) -> CustomerService:
    transport = httpx2.MockTransport(handler)  # type: ignore[arg-type]
    return CustomerService(httpx2.AsyncClient(transport=transport, base_url="http://customer"))


@pytest.mark.anyio
async def test_relays_the_token_and_reads_the_id() -> None:
    customer = uuid4()
    seen: list[httpx2.Request] = []

    def handler(request: httpx2.Request) -> httpx2.Response:
        seen.append(request)
        return httpx2.Response(200, json={"customerId": str(customer)})

    assert await service(handler).customer_id("Bearer t") == customer
    assert seen[0].url.path == "/v1/me"
    assert seen[0].headers["Authorization"] == "Bearer t"


@pytest.mark.anyio
@pytest.mark.parametrize("status", [401, 403])
async def test_rejected_token(status: int) -> None:
    with pytest.raises(UnauthorizedError):
        await service(lambda _r: httpx2.Response(status)).customer_id("Bearer t")


@pytest.mark.anyio
@pytest.mark.parametrize(
    "response",
    [httpx2.Response(500), httpx2.Response(200, json={}), httpx2.Response(200, text="nope")],
)
async def test_unusable_answers(response: httpx2.Response) -> None:
    with pytest.raises(CustomerLookupError):
        await service(lambda _r: response).customer_id("Bearer t")


@pytest.mark.anyio
async def test_unreachable() -> None:
    def handler(request: httpx2.Request) -> httpx2.Response:
        raise httpx2.ConnectError("refused", request=request)

    with pytest.raises(CustomerLookupError):
        await service(handler).customer_id("Bearer t")
