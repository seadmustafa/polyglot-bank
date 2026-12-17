package httpserver

import (
	"bytes"
	"encoding/json"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/http/httputil"
	"net/url"
	"testing"

	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"
	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/baggage"
	"go.opentelemetry.io/otel/propagation"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
	"go.opentelemetry.io/otel/sdk/trace/tracetest"
	"go.opentelemetry.io/otel/trace/noop"

	"github.com/seadmustafa/polyglot-bank/libs/go-platform/telemetry"
)

// recordSpans installs an in-memory tracer provider for one test.
func recordSpans(t *testing.T) *tracetest.SpanRecorder {
	t.Helper()
	recorder := tracetest.NewSpanRecorder()
	otel.SetTracerProvider(sdktrace.NewTracerProvider(sdktrace.WithSpanProcessor(recorder)))
	otel.SetTextMapPropagator(telemetry.Propagator())
	t.Cleanup(func() {
		otel.SetTracerProvider(noop.NewTracerProvider())
		otel.SetTextMapPropagator(propagation.NewCompositeTextMapPropagator())
	})
	return recorder
}

func routedServer(logs *bytes.Buffer) *Server {
	return New(Info{Service: "svc", Version: "test"}, slog.New(slog.NewJSONHandler(logs, nil)), Options{
		Routes: func(mux *http.ServeMux) {
			mux.HandleFunc("GET /v1/things/{id}", func(w http.ResponseWriter, _ *http.Request) {
				w.WriteHeader(http.StatusNoContent)
			})
			mux.HandleFunc("/v1/", func(w http.ResponseWriter, _ *http.Request) {
				w.WriteHeader(http.StatusBadGateway)
			})
		},
	})
}

func TestServerSpansAreNamedAfterTheRouteAndContinueTheCallersTrace(t *testing.T) {
	recorder := recordSpans(t)
	var logs bytes.Buffer
	h := routedServer(&logs).Handler()

	req := httptest.NewRequest(http.MethodGet, "/v1/things/42", nil)
	req.Header.Set("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
	h.ServeHTTP(httptest.NewRecorder(), req)

	spans := recorder.Ended()
	if len(spans) != 1 {
		t.Fatalf("got %d spans, want 1", len(spans))
	}
	span := spans[0]
	if span.Name() != "GET /v1/things/{id}" {
		t.Fatalf("span name = %q, want the route pattern", span.Name())
	}
	if got := span.SpanContext().TraceID().String(); got != "4bf92f3577b34da6a3ce929d0e0e4736" {
		t.Fatalf("trace id = %s, want the caller's", got)
	}
	var route string
	for _, a := range span.Attributes() {
		if a.Key == "http.route" {
			route = a.Value.AsString()
		}
	}
	if route != "/v1/things/{id}" {
		t.Fatalf("http.route = %q", route)
	}

	var line map[string]any
	if err := json.Unmarshal(logs.Bytes(), &line); err != nil {
		t.Fatalf("access log is not JSON: %v", err)
	}
	if line["trace_id"] != "4bf92f3577b34da6a3ce929d0e0e4736" || line["span_id"] == "" {
		t.Fatalf("access log lacks the trace ids: %v", line)
	}
}

func TestServerErrorsMarkTheSpan(t *testing.T) {
	recorder := recordSpans(t)
	h := routedServer(&bytes.Buffer{}).Handler()

	h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodPost, "/v1/other", nil))

	spans := recorder.Ended()
	if len(spans) != 1 {
		t.Fatalf("got %d spans, want 1", len(spans))
	}
	if spans[0].Name() != "POST /v1/" {
		t.Fatalf("span name = %q", spans[0].Name())
	}
	if spans[0].Status().Code.String() != "Error" {
		t.Fatalf("status = %v, want Error for a 502", spans[0].Status())
	}
}

func TestProbesAreNotTraced(t *testing.T) {
	recorder := recordSpans(t)
	s := routedServer(&bytes.Buffer{})
	s.SetReady(true)
	h := s.Handler()

	for _, path := range []string{"/health/live", "/health/ready", "/info"} {
		h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, path, nil))
	}
	if n := len(recorder.Ended()); n != 0 {
		t.Fatalf("got %d spans for probes, want 0", n)
	}
}

func TestUnmatchedRequestsAreNamedByMethodOnly(t *testing.T) {
	if got := spanName("", httptest.NewRequest(http.MethodDelete, "/nowhere", nil)); got != http.MethodDelete {
		t.Fatalf("span name = %q", got)
	}
}

func TestPublicEndpointsStartANewTrace(t *testing.T) {
	recorder := recordSpans(t)
	s := New(Info{Service: "edge", Version: "test"}, slog.New(slog.NewJSONHandler(&bytes.Buffer{}, nil)), Options{
		PublicEndpoint: true,
		Routes: func(mux *http.ServeMux) {
			mux.HandleFunc("GET /v1/x", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusOK) })
		},
	})
	req := httptest.NewRequest(http.MethodGet, "/v1/x", nil)
	req.Header.Set("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
	s.Handler().ServeHTTP(httptest.NewRecorder(), req)

	spans := recorder.Ended()
	if len(spans) != 1 {
		t.Fatalf("got %d spans", len(spans))
	}
	if spans[0].SpanContext().TraceID().String() == "4bf92f3577b34da6a3ce929d0e0e4736" {
		t.Fatal("a public endpoint continued a trace chosen by the client")
	}
	if links := spans[0].Links(); len(links) != 1 || links[0].SpanContext.TraceID().String() != "4bf92f3577b34da6a3ce929d0e0e4736" {
		t.Fatalf("links = %v, want one link to the caller's trace", links)
	}
}

func TestPublicEndpointsDropTheClientsBaggage(t *testing.T) {
	recordSpans(t)
	var seen baggage.Baggage
	s := New(Info{Service: "edge", Version: "test"}, slog.New(slog.NewJSONHandler(&bytes.Buffer{}, nil)), Options{
		PublicEndpoint: true,
		Routes: func(mux *http.ServeMux) {
			mux.HandleFunc("GET /v1/x", func(w http.ResponseWriter, r *http.Request) {
				seen = baggage.FromContext(r.Context())
				w.WriteHeader(http.StatusOK)
			})
		},
	})
	req := httptest.NewRequest(http.MethodGet, "/v1/x", nil)
	req.Header.Set("baggage", "user=mallory")
	s.Handler().ServeHTTP(httptest.NewRecorder(), req)

	if seen.Len() != 0 {
		t.Fatalf("the handler saw the client's baggage: %q", seen.String())
	}
}

// The whole hop the gateway makes: a public server whose route calls a service through an
// instrumented transport. The service must not receive the browser's baggage.
func TestClientBaggageDoesNotReachServicesBehindAPublicEndpoint(t *testing.T) {
	recordSpans(t)
	var got http.Header
	service := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		got = r.Header.Clone()
		w.WriteHeader(http.StatusOK)
	}))
	defer service.Close()
	target, err := url.Parse(service.URL)
	if err != nil {
		t.Fatal(err)
	}
	proxy := &httputil.ReverseProxy{
		Rewrite:   func(pr *httputil.ProxyRequest) { pr.SetURL(target) },
		Transport: otelhttp.NewTransport(http.DefaultTransport),
	}
	s := New(Info{Service: "edge", Version: "test"}, slog.New(slog.NewJSONHandler(&bytes.Buffer{}, nil)), Options{
		PublicEndpoint: true,
		Routes:         func(mux *http.ServeMux) { mux.Handle("GET /v1/x", proxy) },
	})
	gateway := httptest.NewServer(s.Handler())
	defer gateway.Close()

	req, err := http.NewRequest(http.MethodGet, gateway.URL+"/v1/x", nil)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("baggage", "user=mallory")
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	_ = res.Body.Close()

	if res.StatusCode != http.StatusOK {
		t.Fatalf("status = %d", res.StatusCode)
	}
	if got.Get("traceparent") == "" {
		t.Fatal("the service got no trace context at all")
	}
	if b := got.Get("baggage"); b != "" {
		t.Fatalf("the client's baggage reached the service: %q", b)
	}
}
