package httpserver

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"testing"
)

func newTestServer() *Server {
	return New(Info{Service: "edge-gateway", Version: "test"}, slog.New(slog.NewJSONHandler(io.Discard, nil)), Options{})
}

func TestLivenessIsAlwaysUp(t *testing.T) {
	rec := httptest.NewRecorder()
	newTestServer().Handler().ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/health/live", nil))

	if rec.Code != http.StatusOK {
		t.Fatalf("status = %d, want 200", rec.Code)
	}
}

func TestReadinessFollowsFlag(t *testing.T) {
	s := newTestServer()
	h := s.Handler()

	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/health/ready", nil))
	if rec.Code != http.StatusServiceUnavailable {
		t.Fatalf("before ready: status = %d, want 503", rec.Code)
	}

	s.SetReady(true)
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/health/ready", nil))
	if rec.Code != http.StatusOK {
		t.Fatalf("after ready: status = %d, want 200", rec.Code)
	}
}

func TestInfoReturnsBuild(t *testing.T) {
	rec := httptest.NewRecorder()
	newTestServer().Handler().ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/info", nil))

	var got Info
	if err := json.NewDecoder(rec.Body).Decode(&got); err != nil {
		t.Fatalf("decode: %v", err)
	}
	if got.Service != "edge-gateway" || got.Version != "test" {
		t.Fatalf("info = %+v", got)
	}
}

func TestSecurityHeadersOnEveryResponse(t *testing.T) {
	for _, path := range []string{"/health/live", "/does-not-exist"} {
		rec := httptest.NewRecorder()
		newTestServer().Handler().ServeHTTP(rec, httptest.NewRequest(http.MethodGet, path, nil))

		for _, header := range []string{
			"Strict-Transport-Security", "X-Content-Type-Options", "X-Frame-Options",
			"Content-Security-Policy", "Referrer-Policy", "Cache-Control",
		} {
			if rec.Header().Get(header) == "" {
				t.Errorf("%s: missing header %s", path, header)
			}
		}
	}
}

func TestUnknownRouteIsProblemJSON(t *testing.T) {
	rec := httptest.NewRecorder()
	newTestServer().Handler().ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/v1/nope", nil))

	if rec.Code != http.StatusNotFound {
		t.Fatalf("status = %d, want 404", rec.Code)
	}
	if ct := rec.Header().Get("Content-Type"); ct != "application/problem+json" {
		t.Fatalf("content-type = %q", ct)
	}
}

func TestRequestIDIsKeptWhenValid(t *testing.T) {
	req := httptest.NewRequest(http.MethodGet, "/health/live", nil)
	req.Header.Set(RequestIDHeader, "abc-12345-def")
	rec := httptest.NewRecorder()
	newTestServer().Handler().ServeHTTP(rec, req)

	if got := rec.Header().Get(RequestIDHeader); got != "abc-12345-def" {
		t.Fatalf("request id = %q", got)
	}
}

func TestRequestIDIsReplacedWhenMalicious(t *testing.T) {
	req := httptest.NewRequest(http.MethodGet, "/health/live", nil)
	req.Header.Set(RequestIDHeader, "bad\nvalue<script>")
	rec := httptest.NewRecorder()
	newTestServer().Handler().ServeHTTP(rec, req)

	got := rec.Header().Get(RequestIDHeader)
	if got == "" || got == "bad\nvalue<script>" || !validRequestID.MatchString(got) {
		t.Fatalf("request id not sanitised: %q", got)
	}
}

func TestReadinessFailsWhenADependencyIsDown(t *testing.T) {
	s := New(Info{}, slog.New(slog.NewJSONHandler(io.Discard, nil)), Options{
		Ready: func(context.Context) error { return errors.New("valkey down") },
	})
	s.SetReady(true)
	rec := httptest.NewRecorder()
	s.Handler().ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/health/ready", nil))
	if rec.Code != http.StatusServiceUnavailable {
		t.Fatalf("status = %d, want 503", rec.Code)
	}
}

func TestFeatureRoutesAreMounted(t *testing.T) {
	s := New(Info{}, slog.New(slog.NewJSONHandler(io.Discard, nil)), Options{
		Routes: func(mux *http.ServeMux) {
			mux.HandleFunc("GET /feature", func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusTeapot) })
		},
	})
	rec := httptest.NewRecorder()
	s.Handler().ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/feature", nil))
	if rec.Code != http.StatusTeapot {
		t.Fatalf("status = %d", rec.Code)
	}
}
