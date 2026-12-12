package proxy

import (
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"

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
