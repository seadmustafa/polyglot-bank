package proxy

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"

	"go.opentelemetry.io/otel"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
	"go.opentelemetry.io/otel/sdk/trace/tracetest"
	"go.opentelemetry.io/otel/trace/noop"

	"github.com/seadmustafa/polyglot-bank/libs/go-platform/telemetry"
)

func TestUpstreamGetsTheGatewaysTraceContextNotTheBrowsers(t *testing.T) {
	recorder := tracetest.NewSpanRecorder()
	otel.SetTracerProvider(sdktrace.NewTracerProvider(sdktrace.WithSpanProcessor(recorder)))
	otel.SetTextMapPropagator(telemetry.Propagator())
	t.Cleanup(func() { otel.SetTracerProvider(noop.NewTracerProvider()) })

	var got http.Header
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got = r.Header.Clone()
		w.WriteHeader(http.StatusOK)
	}))
	defer upstream.Close()
	p := newProxy(t, map[string]string{"/v1/accounts": upstream.URL}, 10)

	ctx, parent := otel.Tracer("test").Start(context.Background(), "gateway server span")
	req := httptest.NewRequest(http.MethodGet, "/v1/accounts", nil).WithContext(ctx)
	req.Header.Set("traceparent", "00-11111111111111111111111111111111-2222222222222222-01")
	req.Header.Set("baggage", "user=mallory")
	withSession(p.Handler()).ServeHTTP(httptest.NewRecorder(), req)
	parent.End()

	traceparent := got.Get("traceparent")
	want := parent.SpanContext().TraceID().String()
	if len(traceparent) != 55 || traceparent[3:35] != want {
		t.Fatalf("upstream traceparent = %q, want one in trace %s", traceparent, want)
	}
	if got.Get("baggage") != "" {
		t.Fatalf("browser baggage reached the service: %q", got.Get("baggage"))
	}
	var client int
	for _, s := range recorder.Ended() {
		if s.SpanKind().String() == "client" {
			client++
		}
	}
	if client != 1 {
		t.Fatalf("got %d client spans, want 1 for the upstream call", client)
	}
}
