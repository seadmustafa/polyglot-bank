"""HTTP application: health, readiness and build info.

Phase 1 ships the shell. The Kafka projections, history queries and statements
arrive in Phase 4 behind the same application factory.
"""

from collections.abc import AsyncIterator, Awaitable, Callable
from contextlib import asynccontextmanager
from typing import Any

import uvicorn
from fastapi import FastAPI, Request, Response
from fastapi.responses import JSONResponse

from insights_service.settings import Settings

SECURITY_HEADERS = {
    "X-Content-Type-Options": "nosniff",
    "X-Frame-Options": "DENY",
    "Cache-Control": "no-store",
    "Content-Security-Policy": "default-src 'none'; frame-ancestors 'none'",
    "Referrer-Policy": "no-referrer",
}


def create_app(settings: Settings | None = None) -> FastAPI:
    """Build the application; tests pass their own settings."""
    settings = settings or Settings()

    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        app.state.ready = True
        yield
        # Report not-ready first so the orchestrator drains traffic before we stop.
        app.state.ready = False

    app = FastAPI(
        title="Polyglot Bank insights service",
        version=settings.service_version,
        lifespan=lifespan,
        # API docs are published from the contracts folder, not served in production.
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
    )
    app.state.ready = False

    @app.middleware("http")
    async def security_headers(
        request: Request, call_next: Callable[[Request], Awaitable[Response]]
    ) -> Response:
        response = await call_next(request)
        response.headers.update(SECURITY_HEADERS)
        return response

    @app.get("/health/live")
    async def live() -> dict[str, str]:
        return {"status": "UP"}

    @app.get("/health/ready")
    async def ready(request: Request) -> JSONResponse:
        if request.app.state.ready:
            return JSONResponse({"status": "UP"})
        return JSONResponse({"status": "DOWN"}, status_code=503)

    @app.get("/info")
    async def info() -> dict[str, str]:
        return {"service": settings.service_name, "version": settings.service_version}

    @app.exception_handler(404)
    async def not_found(_request: Request, _exc: Any) -> JSONResponse:
        return JSONResponse(
            {
                "type": "about:blank",
                "title": "Not Found",
                "status": 404,
                "detail": "No route matches this request.",
            },
            status_code=404,
            media_type="application/problem+json",
        )

    return app


def run() -> None:
    """Console entry point used by the container."""
    settings = Settings()
    uvicorn.run(
        create_app(settings),
        host=settings.listen_host,
        port=settings.listen_port,
        server_header=False,
        proxy_headers=False,
    )
