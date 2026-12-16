"""HTTP application and process entry points.

``insights-service`` serves the read API and runs the projection consumers.
``insights-service replay-dlq`` sends ledger.events dead letters back for another try, then exits.
"""

import asyncio
import logging
import sys
from collections.abc import AsyncIterator, Awaitable, Callable
from contextlib import asynccontextmanager
from typing import Any

import httpx2
import uvicorn
from fastapi import FastAPI, Request, Response
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from insights_service import telemetry
from insights_service.api import ProblemError, Reads, build_router, problem_response
from insights_service.customers import Customers, CustomerService
from insights_service.db import migrate, open_pool
from insights_service.projection import Projector
from insights_service.read_model import ReadModel
from insights_service.runner import replay, start_consumers
from insights_service.settings import Settings

SECURITY_HEADERS = {
    "X-Content-Type-Options": "nosniff",
    "X-Frame-Options": "DENY",
    "Cache-Control": "no-store",
    "Content-Security-Policy": "default-src 'none'; frame-ancestors 'none'",
    "Referrer-Policy": "no-referrer",
}

log = logging.getLogger("insights_service")

Stop = Callable[[], Awaitable[None]]
# Starts the database pool and the consumers; returns the read model and a stop function.
Starter = Callable[[Settings], Awaitable[tuple[Reads | None, Stop]]]


async def _nothing() -> None:
    return None


async def start_platform(settings: Settings) -> tuple[Reads | None, Stop]:
    """Open the database, apply migrations and start the projection consumers."""
    if not settings.database_url:
        log.warning("DATABASE_URL is not set; the read API answers 503")
        return None, _nothing

    pool = await open_pool(settings.database_url, settings.database_pool_max)
    await migrate(pool)
    stop_consumers = await start_consumers(settings, Projector(pool).handle)

    async def stop() -> None:
        await stop_consumers()
        await pool.close()

    return ReadModel(pool), stop


def create_app(
    settings: Settings | None = None,
    *,
    customers: Customers | None = None,
    starter: Starter = start_platform,
) -> FastAPI:
    """Build the application; tests pass their own settings and dependencies."""
    settings = settings or Settings()

    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        reads, stop = await starter(settings)
        app.state.reads = reads
        http: httpx2.AsyncClient | None = None
        if customers is None:
            http = httpx2.AsyncClient(
                base_url=settings.customer_service_url,
                timeout=settings.customer_service_timeout_seconds,
            )
            app.state.customers = CustomerService(http)
        app.state.ready = True
        try:
            yield
        finally:
            # Report not-ready first so the orchestrator drains traffic before we stop.
            app.state.ready = False
            await stop()
            if http is not None:
                await http.aclose()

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
    app.state.reads = None
    app.state.customers = customers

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

    app.include_router(
        build_router(
            get_reads=lambda request: request.app.state.reads,
            get_customers=lambda request: request.app.state.customers,
        )
    )

    @app.exception_handler(ProblemError)
    async def problem(request: Request, exc: ProblemError) -> JSONResponse:
        return problem_response(request, exc.status, exc.title, exc.detail)

    @app.exception_handler(RequestValidationError)
    async def invalid(request: Request, exc: RequestValidationError) -> JSONResponse:
        fields = sorted({str(error["loc"][-1]) for error in exc.errors() if error.get("loc")})
        detail = "Invalid parameter: " + ", ".join(fields) if fields else "Invalid request."
        return problem_response(request, 400, "Bad Request", detail)

    @app.exception_handler(404)
    async def not_found(request: Request, _exc: Any) -> JSONResponse:
        return problem_response(request, 404, "Not Found", "No route matches this request.")

    telemetry.instrument_app(app)
    return app


LOG_FORMAT = "%(asctime)s %(levelname)s %(name)s trace_id=%(trace_id)s %(message)s"


def configure_logging() -> None:
    logging.basicConfig(level=logging.INFO, format=LOG_FORMAT)
    for handler in logging.getLogger().handlers:
        handler.addFilter(telemetry.TraceIdFilter())


def run() -> None:
    """Console entry point used by the container."""
    configure_logging()
    settings = Settings()
    shutdown = telemetry.setup(settings.service_name, settings.service_version)
    try:
        if sys.argv[1:2] == ["replay-dlq"]:
            count = asyncio.run(replay(settings))
            log.info("dead letters replayed: %d", count)
            return
        uvicorn.run(
            create_app(settings),
            host=settings.listen_host,
            port=settings.listen_port,
            server_header=False,
            proxy_headers=False,
        )
    finally:
        shutdown()
