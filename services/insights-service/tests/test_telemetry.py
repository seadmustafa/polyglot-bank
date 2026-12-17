import logging
from collections.abc import Sequence
from typing import Any
from uuid import uuid4

import httpx2
import pytest
from fastapi.testclient import TestClient
from opentelemetry import metrics, trace
from opentelemetry.trace import SpanKind, StatusCode
from test_broker import FakeConsumer, FakeProducer, FakeRecord

from insights_service import telemetry
from insights_service.broker import DLQ_TOPIC, ProjectionConsumer
from insights_service.customers import CustomerService
from insights_service.events import Message, PermanentError
from insights_service.main import LOG_FORMAT, configure_logging, create_app
from insights_service.settings import Settings

TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
TRACE_ID = int("4bf92f3577b34da6a3ce929d0e0e4736", 16)
PARENT_SPAN = int("00f067aa0ba902b7", 16)


@pytest.mark.parametrize(
    ("env", "expected"),
    [
        ({}, False),
        ({"OTEL_EXPORTER_OTLP_ENDPOINT": " "}, False),
        ({"OTEL_EXPORTER_OTLP_ENDPOINT": "http://otel-lgtm:4318"}, True),
        ({"OTEL_EXPORTER_OTLP_TRACES_ENDPOINT": "http://otel-lgtm:4318/v1/traces"}, True),
        (
            {"OTEL_EXPORTER_OTLP_ENDPOINT": "http://otel-lgtm:4318", "OTEL_SDK_DISABLED": "True"},
            False,
        ),
    ],
)
def test_export_needs_an_endpoint_and_can_be_switched_off(
    env: dict[str, str], expected: bool
) -> None:
    assert telemetry.enabled(env) is expected


def test_disabled_setup_exports_nothing_and_shuts_down_quietly(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    installed: list[object] = []
    monkeypatch.setattr(trace, "set_tracer_provider", installed.append)
    shutdown = telemetry.setup("insights-service", "test", {})
    shutdown()
    assert installed == []


def test_enabled_setup_installs_exporters(monkeypatch: pytest.MonkeyPatch) -> None:
    from opentelemetry.instrumentation.psycopg import PsycopgInstrumentor

    tracers: list[Any] = []
    meters: list[Any] = []
    monkeypatch.setattr(trace, "set_tracer_provider", tracers.append)
    monkeypatch.setattr(metrics, "set_meter_provider", meters.append)
    # An endpoint nobody listens on: shutdown must still return.
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_ENDPOINT", "http://127.0.0.1:9")
    monkeypatch.setenv("OTEL_EXPORTER_OTLP_TIMEOUT", "1")
    shutdown = telemetry.setup("insights-service", "1.2.3")
    try:
        assert len(tracers) == 1
        assert len(meters) == 1
        attributes = tracers[0].resource.attributes
        assert attributes["service.name"] == "insights-service"
        assert attributes["service.version"] == "1.2.3"
        assert attributes["service.namespace"] == "polyglot-bank"
    finally:
        shutdown()
        PsycopgInstrumentor().uninstrument()  # type: ignore[no-untyped-call]


def record(headers: Sequence[tuple[str, bytes]]) -> FakeRecord:
    return FakeRecord(headers=[("id", b"e1"), ("eventType", b"FundsDeposited"), *headers])


@pytest.mark.anyio
async def test_events_are_projected_in_the_ledgers_trace(spans: Any) -> None:
    seen: list[int] = []

    async def handler(_: Message) -> None:
        seen.append(trace.get_current_span().get_span_context().trace_id)

    consumer = ProjectionConsumer(
        FakeConsumer([]), FakeProducer(), handler, group="insights-service"
    )
    await consumer.process(record([("traceparent", TRACEPARENT.encode())]))

    assert seen == [TRACE_ID]
    (span,) = spans.get_finished_spans()
    assert span.name == "process ledger.events"
    assert span.kind == SpanKind.CONSUMER
    assert span.parent is not None
    assert span.parent.span_id == PARENT_SPAN
    assert span.attributes["messaging.consumer.group.name"] == "insights-service"
    assert span.attributes["messaging.message.id"] == "e1"
    assert span.status.status_code == StatusCode.UNSET
    # Nothing of the event's trace is left attached once it is done.
    assert not trace.get_current_span().get_span_context().is_valid


@pytest.mark.anyio
async def test_failed_events_keep_their_trace_to_the_dead_letter_topic(spans: Any) -> None:
    async def handler(_: Message) -> None:
        raise PermanentError("bad payload")

    producer = FakeProducer()
    consumer = ProjectionConsumer(FakeConsumer([]), producer, handler)
    await consumer.process(record([("traceparent", TRACEPARENT.encode())]))

    topic, _, _, headers = producer.sent[0]
    assert topic == DLQ_TOPIC
    assert headers["traceparent"] == TRACEPARENT
    (span,) = spans.get_finished_spans()
    assert span.status.status_code == StatusCode.ERROR
    assert span.attributes["pb.event.routed_to"] == DLQ_TOPIC
    assert span.events[0].name == "exception"


@pytest.mark.anyio
async def test_an_event_without_a_trace_starts_one(spans: Any) -> None:
    async def handler(_: Message) -> None:
        return None

    await ProjectionConsumer(FakeConsumer([]), FakeProducer(), handler).process(record([]))
    (span,) = spans.get_finished_spans()
    assert span.parent is None
    assert span.attributes["messaging.consumer.group.name"] == "unknown"


@pytest.mark.anyio
async def test_the_customer_lookup_carries_the_trace(spans: Any) -> None:
    seen: list[httpx2.Request] = []

    def handler(request: httpx2.Request) -> httpx2.Response:
        seen.append(request)
        return httpx2.Response(200, json={"customerId": str(uuid4())})

    client = httpx2.AsyncClient(transport=httpx2.MockTransport(handler), base_url="http://c")
    with telemetry.tracer().start_as_current_span("request") as parent:
        await CustomerService(client).customer_id("Bearer t")
        trace_id = parent.get_span_context().trace_id

    assert seen[0].headers["traceparent"].split("-")[1] == format(trace_id, "032x")
    lookup = next(s for s in spans.get_finished_spans() if s.name == "GET /v1/me")
    assert lookup.kind == SpanKind.CLIENT
    assert lookup.attributes["http.response.status_code"] == 200


@pytest.mark.anyio
async def test_a_failing_customer_service_marks_the_span(spans: Any) -> None:
    def handler(_: httpx2.Request) -> httpx2.Response:
        return httpx2.Response(503)

    client = httpx2.AsyncClient(transport=httpx2.MockTransport(handler), base_url="http://c")
    with pytest.raises(Exception, match="503"):
        await CustomerService(client).customer_id("Bearer t")
    lookup = next(s for s in spans.get_finished_spans() if s.name == "GET /v1/me")
    assert lookup.status.status_code == StatusCode.ERROR


def test_http_requests_continue_the_callers_trace_and_probes_are_not_traced(spans: Any) -> None:
    app = create_app(Settings(service_name="insights-service", service_version="test"))
    with TestClient(app) as client:
        client.get("/health/ready")
        client.get("/v1/insights/nothing-here", headers={"traceparent": TRACEPARENT})
    finished = spans.get_finished_spans()
    assert all("/health" not in s.name for s in finished)
    server = [s for s in finished if s.kind == SpanKind.SERVER]
    assert len(server) == 1
    assert server[0].context.trace_id == TRACE_ID


def test_log_lines_carry_the_trace_id(spans: Any) -> None:
    filtered = logging.makeLogRecord({"msg": "hello"})
    assert telemetry.TraceIdFilter().filter(filtered)
    assert filtered.trace_id == ""
    with telemetry.tracer().start_as_current_span("work") as span:
        inside = logging.makeLogRecord({"msg": "hello"})
        telemetry.TraceIdFilter().filter(inside)
        assert inside.trace_id == format(span.get_span_context().trace_id, "032x")
        assert inside.span_id == format(span.get_span_context().span_id, "016x")


def test_configure_logging_adds_the_trace_filter(monkeypatch: pytest.MonkeyPatch) -> None:
    root = logging.getLogger()
    monkeypatch.setattr(root, "handlers", [])
    configure_logging()
    assert "trace_id" in LOG_FORMAT
    assert any(isinstance(f, telemetry.TraceIdFilter) for h in root.handlers for f in h.filters)
