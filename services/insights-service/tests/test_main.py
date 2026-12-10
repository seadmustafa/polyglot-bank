from collections.abc import Iterator

import pytest
from fastapi.testclient import TestClient

from insights_service.main import SECURITY_HEADERS, create_app
from insights_service.settings import Settings


@pytest.fixture
def client() -> Iterator[TestClient]:
    app = create_app(Settings(service_name="insights-service", service_version="test"))
    with TestClient(app) as test_client:
        yield test_client


def test_liveness_is_up(client: TestClient) -> None:
    response = client.get("/health/live")
    assert response.status_code == 200
    assert response.json() == {"status": "UP"}


def test_ready_after_startup(client: TestClient) -> None:
    assert client.get("/health/ready").status_code == 200


def test_not_ready_before_startup() -> None:
    # Without the context manager the lifespan never runs, as before start-up.
    response = TestClient(create_app(Settings())).get("/health/ready")
    assert response.status_code == 503


def test_info_returns_build(client: TestClient) -> None:
    assert client.get("/info").json() == {"service": "insights-service", "version": "test"}


def test_unknown_route_is_problem_json(client: TestClient) -> None:
    response = client.get("/v1/nope")
    assert response.status_code == 404
    assert response.headers["content-type"] == "application/problem+json"


@pytest.mark.parametrize("path", ["/health/live", "/v1/nope"])
def test_security_headers_on_every_response(client: TestClient, path: str) -> None:
    response = client.get(path)
    for header, value in SECURITY_HEADERS.items():
        assert response.headers[header] == value


def test_openapi_docs_are_not_exposed(client: TestClient) -> None:
    assert client.get("/docs").status_code == 404
    assert client.get("/openapi.json").status_code == 404
