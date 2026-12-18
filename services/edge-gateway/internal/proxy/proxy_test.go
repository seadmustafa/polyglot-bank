package proxy

import (
	"bufio"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"

	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/auth"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/ratelimit"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/session"
)

func newProxy(t *testing.T, routes map[string]string, limit int) *Proxy {
	t.Helper()
	var rs []Route
	for prefix, raw := range routes {
		u, _ := url.Parse(raw)
		rs = append(rs, Route{Prefix: prefix, Upstream: u})
	}
	return New(Options{Routes: rs, LimitPerMin: limit}, ratelimit.NewMemory(), slog.New(slog.NewJSONHandler(io.Discard, nil)))
}

// withSession runs the handler as auth.RequireSession would, with a signed-in user.
func withSession(h http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sess := &session.Session{Subject: "u", AccessToken: "token"}
		h.ServeHTTP(w, r.WithContext(auth.WithSession(r.Context(), "sid", sess)))
	})
}

func TestLongestPrefixWins(t *testing.T) {
	p := newProxy(t, map[string]string{"/v1/me": "http://customer", "/v1/me/kyc": "http://kyc", "/v1/accounts": "http://ledger"}, 10)
	cases := map[string]bool{
		"/v1/me":           true,
		"/v1/me/kyc":       true,
		"/v1/accounts/abc": true,
		"/v1/meowmix":      false, // a prefix must end at a path segment
		"/v1/accounts/../": false,
		"/v1//accounts":    false,
		"/v1/transfers":    false,
	}
	for path, want := range cases {
		if got := p.match(path) != nil; got != want {
			t.Errorf("match(%q) = %v, want %v", path, got, want)
		}
	}
	if p.match("/v1/me/kyc") != p.proxies["/v1/me/kyc"] {
		t.Error("longest prefix not chosen")
	}
}

func TestUpstreamDownIsProblem502(t *testing.T) {
	dead := httptest.NewServer(http.NotFoundHandler())
	dead.Close()
	p := newProxy(t, map[string]string{"/v1/accounts": dead.URL}, 10)

	rec := httptest.NewRecorder()
	withSession(p.Handler()).ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/v1/accounts", nil))
	if rec.Code != http.StatusBadGateway || rec.Header().Get("Content-Type") != "application/problem+json" {
		t.Fatalf("status = %d %s", rec.Code, rec.Header().Get("Content-Type"))
	}
	if strings.Contains(rec.Body.String(), "connection refused") {
		t.Error("internal error details leaked")
	}
}

func TestOversizedBodyIsRejected(t *testing.T) {
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if _, err := io.ReadAll(r.Body); err != nil {
			http.Error(w, "too large", http.StatusRequestEntityTooLarge)
		}
	}))
	defer up.Close()
	p := newProxy(t, map[string]string{"/v1/accounts": up.URL}, 10)

	rec := httptest.NewRecorder()
	big := strings.NewReader(strings.Repeat("x", MaxBodyBytes+1))
	withSession(p.Handler()).ServeHTTP(rec, httptest.NewRequest(http.MethodPost, "/v1/accounts", big))
	if rec.Code < 400 {
		t.Fatalf("oversized body accepted: %d", rec.Code)
	}
}

func TestPerUserRateLimit(t *testing.T) {
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {}))
	defer up.Close()
	p := newProxy(t, map[string]string{"/v1/accounts": up.URL}, 1)
	h := withSession(p.Handler())

	first := httptest.NewRecorder()
	h.ServeHTTP(first, httptest.NewRequest(http.MethodGet, "/v1/accounts", nil))
	second := httptest.NewRecorder()
	h.ServeHTTP(second, httptest.NewRequest(http.MethodGet, "/v1/accounts", nil))
	if first.Code != http.StatusOK || second.Code != http.StatusTooManyRequests {
		t.Fatalf("codes = %d, %d", first.Code, second.Code)
	}
}

func TestSecurityHeadersAreSentOnce(t *testing.T) {
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Cache-Control", "max-age=60")
		w.Header().Set("Set-Cookie", "upstream=1")
		w.Header().Set("Content-Type", "application/json")
		_, _ = io.WriteString(w, "{}")
	}))
	defer upstream.Close()
	p := newProxy(t, map[string]string{"/v1/accounts": upstream.URL}, 10)

	// Stand in for the gateway's server middleware, which sets these before the proxy runs.
	gateway := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Content-Type-Options", "nosniff")
		w.Header().Set("Cache-Control", "no-store")
		withSession(p.Handler()).ServeHTTP(w, r)
	})
	rec := httptest.NewRecorder()
	gateway.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/v1/accounts", nil))

	if rec.Code != http.StatusOK {
		t.Fatalf("status = %d", rec.Code)
	}
	if got := rec.Header().Values("X-Content-Type-Options"); len(got) != 1 || got[0] != "nosniff" {
		t.Errorf("X-Content-Type-Options = %q, want one nosniff", got)
	}
	if got := rec.Header().Values("Cache-Control"); len(got) != 1 || got[0] != "no-store" {
		t.Errorf("Cache-Control = %q, want the gateway's no-store only", got)
	}
	if rec.Header().Get("Set-Cookie") != "" {
		t.Error("upstream cookie reached the browser")
	}
	if rec.Header().Get("Content-Type") != "application/json" {
		t.Error("ordinary upstream headers must pass through")
	}
}

// A server-sent events response must pass through as it is written and outlive the server's
// WriteTimeout, which ends every other response.
func TestStreamsFlowThroughPastTheWriteTimeout(t *testing.T) {
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer token" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		w.Header().Set("Content-Type", "text/event-stream")
		rc := http.NewResponseController(w)
		for i := range 3 {
			_, _ = fmt.Fprintf(w, "event: tick\ndata: %d\n\n", i)
			_ = rc.Flush()
			time.Sleep(150 * time.Millisecond)
		}
	}))
	defer up.Close()
	u, _ := url.Parse(up.URL)
	p := New(Options{
		Routes:      []Route{{Prefix: "/v1/notifications", Upstream: u}},
		LimitPerMin: 10, Streams: []string{"/v1/notifications/stream"},
	}, ratelimit.NewMemory(), slog.New(slog.NewJSONHandler(io.Discard, nil)))

	gw := httptest.NewUnstartedServer(withSession(p.Handler()))
	gw.Config.WriteTimeout = 200 * time.Millisecond
	gw.Start()
	defer gw.Close()

	start := time.Now()
	res, err := http.Get(gw.URL + "/v1/notifications/stream") //nolint:noctx // test
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = res.Body.Close() }()
	first, err := bufio.NewReader(res.Body).ReadString('\n')
	if err != nil || first != "event: tick\n" {
		t.Fatalf("first line %q, %v", first, err)
	}
	if waited := time.Since(start); waited > 300*time.Millisecond {
		t.Fatalf("first event took %v: the stream was buffered", waited)
	}
	rest, err := io.ReadAll(res.Body)
	if err != nil {
		t.Fatalf("stream cut after %v: %v", time.Since(start), err)
	}
	if !strings.Contains(string(rest), "data: 2") {
		t.Fatalf("stream ended early: %q", rest)
	}

	// The same path is an ordinary request for anything but GET, and other paths keep the
	// server's timeout.
	if p.isStream("/v1/notifications") || !p.isStream("/v1/notifications/stream") {
		t.Fatal("only the exact stream path streams")
	}
}
