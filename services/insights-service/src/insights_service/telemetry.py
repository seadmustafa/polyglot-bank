"""OpenTelemetry for the insights service (ADR 0013).

With ``OTEL_EXPORTER_OTLP_ENDPOINT`` set, spans and metrics go to that collector over
OTLP/HTTP. Without it, or with ``OTEL_SDK_DISABLED=true``, nothing is exported, but the W3C
``traceparent`` the service receives is still read so log lines carry the caller's trace id.

Three places carry a trace across a process boundary here: HTTP requests (the FastAPI
instrumentation), ledger events (the ``traceparent`` Kafka header the outbox relay writes, read
in :mod:`insights_service.broker`) and the call to customer-service (:func:`inject`).
"""

import logging
import os
from collections.abc import Callable, Iterator, Mapping, MutableMapping
from contextlib import contextmanager
from typing import Any

from fastapi import FastAPI
from opentelemetry import context, metrics, propagate, trace
from opentelemetry.baggage.propagation import W3CBaggagePropagator
from opentelemetry.propagators.composite import CompositePropagator
from opentelemetry.sdk.resources import Resource
from opentelemetry.trace import Span, SpanKind, Status, StatusCode
from opentelemetry.trace.propagation.tracecontext import TraceContextTextMapPropagator

TRACER_NAME = "insights_service"
# Probes and build info would only add noise to the traces and the latency figures.
EXCLUDED_URLS = "health/live,health/ready,info"

Shutdown = Callable[[], None]


def enabled(env: Mapping[str, str] | None = None) -> bool:
    """Whether spans and metrics should be exported, from the standard variables."""
    env = os.environ if env is None else env
    if env.get("OTEL_SDK_DISABLED", "").strip().lower() == "true":
        return False
    return any(
        env.get(name, "").strip()
        for name in ("OTEL_EXPORTER_OTLP_ENDPOINT", "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT")
    )


def install_propagator() -> None:
    """W3C trace context and baggage, the same on every service."""
    propagate.set_global_textmap(
        CompositePropagator([TraceContextTextMapPropagator(), W3CBaggagePropagator()])
    )


def resource(service: str, version: str) -> Resource:
    return Resource.create(
        {
            "service.name": service,
            "service.version": version,
            "service.namespace": "polyglot-bank",
        }
    )


def _nothing() -> None:
    return None


def setup(service: str, version: str, env: Mapping[str, str] | None = None) -> Shutdown:
    """Install the propagator and, when enabled, the OTLP exporters; return their shutdown."""
    install_propagator()
    if not enabled(env):
        return _nothing

    # Imported here so that a service without a collector never loads the exporters.
    from opentelemetry.exporter.otlp.proto.http.metric_exporter import OTLPMetricExporter
    from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter
    from opentelemetry.instrumentation.psycopg import PsycopgInstrumentor
    from opentelemetry.sdk.metrics import MeterProvider
    from opentelemetry.sdk.metrics.export import PeriodicExportingMetricReader
    from opentelemetry.sdk.trace import TracerProvider
    from opentelemetry.sdk.trace.export import BatchSpanProcessor

    res = resource(service, version)
    tracer_provider = TracerProvider(resource=res)
    tracer_provider.add_span_processor(BatchSpanProcessor(OTLPSpanExporter()))
    meter_provider = MeterProvider(
        resource=res,
        metric_readers=[
            PeriodicExportingMetricReader(OTLPMetricExporter(), export_interval_millis=15_000)
        ],
    )
    trace.set_tracer_provider(tracer_provider)
    metrics.set_meter_provider(meter_provider)
    # Query text is recorded with its placeholders only; parameters never leave the process.
    PsycopgInstrumentor().instrument(enable_commenter=False)  # type: ignore[no-untyped-call]

    def shutdown() -> None:
        tracer_provider.shutdown()
        meter_provider.shutdown()

    return shutdown


def instrument_app(app: FastAPI) -> None:
    """Server spans and HTTP metrics for every route except probes and build info."""
    from opentelemetry.instrumentation.fastapi import FastAPIInstrumentor

    FastAPIInstrumentor.instrument_app(
        app, excluded_urls=EXCLUDED_URLS, exclude_spans=["receive", "send"]
    )


def tracer() -> trace.Tracer:
    return trace.get_tracer(TRACER_NAME)


def inject(headers: MutableMapping[str, str]) -> None:
    """Add the current trace context to outgoing HTTP headers."""
    propagate.inject(headers)


@contextmanager
def consume(
    topic: str, group: str, headers: Mapping[str, str], attributes: Mapping[str, Any]
) -> Iterator[Span]:
    """A consumer span for one event, continuing the trace its producer started."""
    parent = propagate.extract(headers)
    token = context.attach(parent)
    try:
        with tracer().start_as_current_span(
            f"process {topic}",
            kind=SpanKind.CONSUMER,
            attributes={
                "messaging.system": "kafka",
                "messaging.operation.type": "process",
                "messaging.consumer.group.name": group,
                **attributes,
            },
        ) as span:
            yield span
    finally:
        context.detach(token)


def mark_failed(span: Span, exc: BaseException, routed_to: str) -> None:
    span.record_exception(exc)
    span.set_attribute("pb.event.routed_to", routed_to)
    span.set_status(Status(StatusCode.ERROR, f"event failed; routed to {routed_to}"))


class TraceIdFilter(logging.Filter):
    """Adds ``trace_id`` and ``span_id`` to every log record, empty outside a trace."""

    def filter(self, record: logging.LogRecord) -> bool:
        ctx = trace.get_current_span().get_span_context()
        record.trace_id = format(ctx.trace_id, "032x") if ctx.is_valid else ""
        record.span_id = format(ctx.span_id, "016x") if ctx.is_valid else ""
        return True
