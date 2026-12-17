// Package telemetry wires OpenTelemetry tracing and metrics for every Polyglot Bank Go service
// (ADR 0013). Traces and metrics leave over OTLP/HTTP; context crosses process boundaries as W3C
// trace context (traceparent) on HTTP requests and Kafka records.
//
// Exporters follow the standard OTEL_* environment variables. When no OTLP endpoint is set, or
// OTEL_SDK_DISABLED=true, only the propagator is installed: spans still carry context from caller
// to callee, but nothing is recorded or exported. Unit tests therefore need no collector.
package telemetry

import (
	"context"
	"errors"
	"fmt"
	"os"
	"strings"
	"time"

	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/exporters/otlp/otlpmetric/otlpmetrichttp"
	"go.opentelemetry.io/otel/exporters/otlp/otlptrace/otlptracehttp"
	"go.opentelemetry.io/otel/propagation"
	sdkmetric "go.opentelemetry.io/otel/sdk/metric"
	"go.opentelemetry.io/otel/sdk/resource"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
	semconv "go.opentelemetry.io/otel/semconv/v1.45.0"
	"go.opentelemetry.io/otel/trace"
)

// Service identifies the process in every span and metric.
type Service struct {
	Name    string
	Version string
}

// Shutdown flushes buffered telemetry; call it once, after the server has drained.
type Shutdown func(context.Context) error

// Propagator is the context format used on every hop: W3C trace context and baggage.
func Propagator() propagation.TextMapPropagator {
	return propagation.NewCompositeTextMapPropagator(propagation.TraceContext{}, propagation.Baggage{})
}

// Enabled reports whether the environment asks for telemetry to be exported.
func Enabled() bool {
	if strings.EqualFold(strings.TrimSpace(os.Getenv("OTEL_SDK_DISABLED")), "true") {
		return false
	}
	for _, key := range []string{"OTEL_EXPORTER_OTLP_ENDPOINT", "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT"} {
		if strings.TrimSpace(os.Getenv(key)) != "" {
			return true
		}
	}
	return false
}

// Setup installs the global propagator and, when Enabled, the tracer and meter providers.
func Setup(ctx context.Context, svc Service) (Shutdown, error) {
	otel.SetTextMapPropagator(Propagator())
	if !Enabled() {
		return func(context.Context) error { return nil }, nil
	}

	res, err := resource.Merge(resource.Default(), resource.NewWithAttributes(semconv.SchemaURL,
		semconv.ServiceName(svc.Name),
		semconv.ServiceVersion(svc.Version),
		semconv.ServiceNamespace("polyglot-bank"),
	))
	if err != nil {
		return nil, fmt.Errorf("telemetry: resource: %w", err)
	}
	// OTEL_RESOURCE_ATTRIBUTES (for example deployment.environment.name) wins over the defaults.
	if fromEnv, envErr := resource.New(ctx, resource.WithFromEnv()); envErr == nil {
		if merged, mergeErr := resource.Merge(res, fromEnv); mergeErr == nil {
			res = merged
		}
	}

	traceExporter, err := otlptracehttp.New(ctx)
	if err != nil {
		return nil, fmt.Errorf("telemetry: trace exporter: %w", err)
	}
	metricExporter, err := otlpmetrichttp.New(ctx)
	if err != nil {
		return nil, errors.Join(fmt.Errorf("telemetry: metric exporter: %w", err), traceExporter.Shutdown(ctx))
	}

	// The sampler comes from OTEL_TRACES_SAMPLER(_ARG); the default is parent-based always-on.
	tracerProvider := sdktrace.NewTracerProvider(
		sdktrace.WithResource(res),
		sdktrace.WithBatcher(traceExporter),
	)
	meterProvider := sdkmetric.NewMeterProvider(
		sdkmetric.WithResource(res),
		sdkmetric.WithReader(sdkmetric.NewPeriodicReader(metricExporter, sdkmetric.WithInterval(15*time.Second))),
	)
	otel.SetTracerProvider(tracerProvider)
	otel.SetMeterProvider(meterProvider)

	return func(ctx context.Context) error {
		return errors.Join(tracerProvider.Shutdown(ctx), meterProvider.Shutdown(ctx))
	}, nil
}

// TraceIDs returns the trace and span ids of the span in ctx, for log correlation; both are empty
// when ctx carries no valid span.
func TraceIDs(ctx context.Context) (traceID, spanID string) {
	sc := trace.SpanContextFromContext(ctx)
	if !sc.IsValid() {
		return "", ""
	}
	return sc.TraceID().String(), sc.SpanID().String()
}
