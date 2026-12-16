package auth_test

import (
	"encoding/json"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/seadmustafa/polyglot-bank/libs/go-platform/httpserver"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/auth"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/oidc"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/oidc/oidctest"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/proxy"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/ratelimit"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/session"
)

const appBase = "http://app.test"

// upstream records what the gateway forwarded.
type upstream struct {
	mu   sync.Mutex
	last *http.Request
	body string
}

type harness struct {
	t        *testing.T
	provider *oidctest.Provider
	handler  http.Handler
	up       *upstream
	cookies  map[string]*http.Cookie
	// what a second gateway replica shares with the first
	store   *session.Store
	limiter ratelimit.Limiter
	client  *oidc.Client
	upURL   *url.URL
}

// replica builds another gateway in front of the same session store, as a second pod would be.
// wrap, if not nil, wraps the OIDC client the replica uses.
func (h *harness) replica(authLimit int, wrap func(auth.Provider) auth.Provider) http.Handler {
	var provider auth.Provider = h.client
	if wrap != nil {
		provider = wrap(provider)
	}
	return gateway(h.store, provider, h.limiter, h.upURL, authLimit)
}

func gateway(store *session.Store, provider auth.Provider, limiter ratelimit.Limiter, upURL *url.URL, authLimit int) http.Handler {
	log := slog.New(slog.NewJSONHandler(io.Discard, nil))
	h := auth.New(store, provider, limiter, auth.Options{AppBaseURL: appBase, IdleTTL: time.Hour, AuthLimitPerMin: authLimit, SessionLimitPerMin: 1000}, log)
	api := proxy.New(proxy.Options{Routes: []proxy.Route{{Prefix: "/v1/accounts", Upstream: upURL}}, LimitPerMin: 100}, limiter, log)
	return httpserver.New(httpserver.Info{}, log, httpserver.Options{Routes: func(mux *http.ServeMux) {
		h.Register(mux)
		mux.Handle("/v1/", h.RequireSession(api.Handler()))
	}}).Handler()
}

func newHarness(t *testing.T, authLimit int) *harness {
	t.Helper()
	p := oidctest.New(t)
	up := &upstream{}
	upSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, _ := io.ReadAll(r.Body)
		up.mu.Lock()
		up.last, up.body = r.Clone(r.Context()), string(b)
		up.mu.Unlock()
		http.SetCookie(w, &http.Cookie{Name: "upstream", Value: "leak"})
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"ok":true}`))
	}))
	t.Cleanup(upSrv.Close)
	upURL, _ := url.Parse(upSrv.URL)

	store, err := session.NewStore(session.NewMemoryKV(), strings.Repeat("k", 32))
	if err != nil {
		t.Fatal(err)
	}
	limiter := ratelimit.NewMemory()
	client := oidc.New(oidc.Config{
		Endpoints: oidc.Endpoints{Issuer: p.Issuer, AuthURL: p.Issuer + "/auth", TokenURL: p.Issuer + "/token",
			JWKSURL: p.Issuer + "/certs", EndSession: p.Issuer + "/logout"},
		ClientID: p.ClientID, ClientSecret: "client-secret", RedirectURL: appBase + "/auth/callback", APIAudience: p.Audience,
	}, nil)
	return &harness{t: t, provider: p, handler: gateway(store, client, limiter, upURL, authLimit), up: up,
		cookies: map[string]*http.Cookie{}, store: store, limiter: limiter, client: client, upURL: upURL}
}

func (h *harness) do(method, target string, body io.Reader, headers map[string]string) *http.Response {
	h.t.Helper()
	req := httptest.NewRequest(method, target, body)
	for _, c := range h.cookies {
		req.AddCookie(c)
	}
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	rec := httptest.NewRecorder()
	h.handler.ServeHTTP(rec, req)
	resp := rec.Result()
	for _, c := range resp.Cookies() {
		if c.MaxAge < 0 {
			delete(h.cookies, c.Name)
		} else {
			h.cookies[c.Name] = c
		}
	}
	return resp
}

// login drives the whole code flow and returns the CSRF token.
func (h *harness) login(returnTo string, ttl time.Duration) string {
	h.t.Helper()
	return h.loginExpecting(returnTo, appBase+returnTo, ttl)
}

func (h *harness) loginExpecting(returnTo, wantRedirect string, ttl time.Duration) string {
	h.t.Helper()
	resp := h.do(http.MethodGet, "/auth/login?returnTo="+url.QueryEscape(returnTo), nil, nil)
	if resp.StatusCode != http.StatusFound {
		h.t.Fatalf("login status = %d", resp.StatusCode)
	}
	authURL, _ := url.Parse(resp.Header.Get("Location"))
	q := authURL.Query()
	h.provider.AddCode("code-1", oidctest.Grant{Subject: "user-1", Email: "ada@example.com", Name: "Ada",
		Roles: []string{"customer"}, Nonce: q.Get("nonce"), TTL: ttl})

	resp = h.do(http.MethodGet, "/auth/callback?code=code-1&state="+q.Get("state"), nil, nil)
	if resp.StatusCode != http.StatusFound {
		body, _ := io.ReadAll(resp.Body)
		h.t.Fatalf("callback status = %d: %s", resp.StatusCode, body)
	}
	if got := resp.Header.Get("Location"); got != wantRedirect {
		h.t.Fatalf("redirect = %q, want %q", got, wantRedirect)
	}
	return h.sessionInfo()["csrfToken"].(string)
}

func (h *harness) sessionInfo() map[string]any {
	h.t.Helper()
	var v map[string]any
	_ = json.NewDecoder(h.do(http.MethodGet, "/auth/session", nil, nil).Body).Decode(&v)
	return v
}

func TestFullLoginProxyAndLogout(t *testing.T) {
	h := newHarness(t, 100)
	if h.sessionInfo()["authenticated"] != false {
		t.Fatal("anonymous visitor reported as signed in")
	}

	csrf := h.login("/accounts", 5*time.Minute)
	info := h.sessionInfo()
	user := info["user"].(map[string]any)
	if info["authenticated"] != true || user["email"] != "ada@example.com" || csrf == "" {
		t.Fatalf("session = %v", info)
	}
	if c := h.cookies[auth.SessionCookie]; c == nil || !c.HttpOnly || !c.Secure || c.SameSite != http.SameSiteStrictMode {
		t.Fatalf("session cookie not hardened: %+v", c)
	}

	// Reads are proxied with the access token and without browser cookies.
	resp := h.do(http.MethodGet, "/v1/accounts", nil, nil)
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("proxy status = %d", resp.StatusCode)
	}
	if !strings.HasPrefix(h.up.last.Header.Get("Authorization"), "Bearer ey") {
		t.Error("upstream did not get the access token")
	}
	if h.up.last.Header.Get("Cookie") != "" {
		t.Error("browser cookies leaked to the upstream")
	}
	if resp.Header.Get("Set-Cookie") != "" {
		t.Error("upstream cookies leaked to the browser")
	}
	if resp.Header.Get("RateLimit-Remaining") == "" {
		t.Error("rate limit headers missing")
	}

	// Writes need the CSRF token.
	if resp := h.do(http.MethodPost, "/v1/accounts", strings.NewReader(`{}`), nil); resp.StatusCode != http.StatusForbidden {
		t.Fatalf("POST without CSRF = %d, want 403", resp.StatusCode)
	}
	if resp := h.do(http.MethodPost, "/v1/accounts", strings.NewReader(`{"currency":"TRY"}`), map[string]string{auth.CSRFHeader: csrf}); resp.StatusCode != http.StatusOK {
		t.Fatalf("POST with CSRF = %d", resp.StatusCode)
	}
	if h.up.body != `{"currency":"TRY"}` || h.up.last.Header.Get(auth.CSRFHeader) != "" {
		t.Error("body not forwarded or CSRF header leaked upstream")
	}

	// Logout ends the session and returns the provider logout URL.
	resp = h.do(http.MethodPost, "/auth/logout", nil, map[string]string{auth.CSRFHeader: csrf})
	var out map[string]string
	_ = json.NewDecoder(resp.Body).Decode(&out)
	if resp.StatusCode != http.StatusOK || !strings.HasPrefix(out["logoutUrl"], h.provider.Issuer+"/logout?") {
		t.Fatalf("logout = %d %v", resp.StatusCode, out)
	}
	if h.sessionInfo()["authenticated"] != false {
		t.Fatal("session survived logout")
	}
}

func TestAPIRequiresASession(t *testing.T) {
	h := newHarness(t, 100)
	if resp := h.do(http.MethodGet, "/v1/accounts", nil, nil); resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("status = %d, want 401", resp.StatusCode)
	}
	if resp := h.do(http.MethodGet, "/v1/accounts", nil, map[string]string{"Cookie": auth.SessionCookie + "=forged"}); resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("forged cookie status = %d, want 401", resp.StatusCode)
	}
}

func TestUnknownAPIRouteIs404AfterLogin(t *testing.T) {
	h := newHarness(t, 100)
	h.login("/", 5*time.Minute)
	if resp := h.do(http.MethodGet, "/v1/transfers", nil, nil); resp.StatusCode != http.StatusNotFound {
		t.Fatalf("status = %d, want 404", resp.StatusCode)
	}
}

func TestCallbackRejectsLoginCSRFAndReplay(t *testing.T) {
	h := newHarness(t, 100)
	resp := h.do(http.MethodGet, "/auth/login", nil, nil)
	state := mustQuery(t, resp.Header.Get("Location"), "state")

	// Another browser (no login cookie) cannot complete this login.
	saved := h.cookies
	h.cookies = map[string]*http.Cookie{}
	if resp := h.do(http.MethodGet, "/auth/callback?code=x&state="+state, nil, nil); resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("callback without login cookie = %d, want 400", resp.StatusCode)
	}
	h.cookies = saved

	// A state value works once.
	h.provider.AddCode("code-1", oidctest.Grant{Subject: "u", Nonce: mustQuery(t, resp.Header.Get("Location"), "nonce")})
	if resp := h.do(http.MethodGet, "/auth/callback?code=code-1&state="+state, nil, nil); resp.StatusCode != http.StatusFound {
		t.Fatalf("first callback = %d", resp.StatusCode)
	}
	h.cookies[auth.LoginCookie] = &http.Cookie{Name: auth.LoginCookie, Value: state}
	if resp := h.do(http.MethodGet, "/auth/callback?code=code-1&state="+state, nil, nil); resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("replayed callback = %d, want 400", resp.StatusCode)
	}
}

func TestOpenRedirectsAreBlocked(t *testing.T) {
	for _, evil := range []string{"https://evil.example", "//evil.example", "/\\evil.example", "javascript:alert(1)"} {
		t.Run(evil, func(t *testing.T) {
			h := newHarness(t, 100)
			h.loginExpecting(evil, appBase+"/", 5*time.Minute)
		})
	}
}

func TestExpiringTokenIsRefreshedAndRevokedRefreshEndsSession(t *testing.T) {
	h := newHarness(t, 100)
	h.login("/", 10*time.Second) // inside the 30 s refresh margin
	before := h.provider.TokenCalls

	if resp := h.do(http.MethodGet, "/v1/accounts", nil, nil); resp.StatusCode != http.StatusOK {
		t.Fatalf("status = %d", resp.StatusCode)
	}
	if h.provider.TokenCalls != before+1 {
		t.Fatalf("token endpoint calls = %d, want a refresh", h.provider.TokenCalls-before)
	}

	// Simulate revocation: the provider forgets every refresh token.
	h.provider.ForgetRefreshTokens()
	if resp := h.do(http.MethodGet, "/v1/accounts", nil, nil); resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("after revocation status = %d, want 401", resp.StatusCode)
	}
	if h.sessionInfo()["authenticated"] != false {
		t.Fatal("revoked session still active")
	}
}

func TestLoginIsRateLimitedPerIP(t *testing.T) {
	h := newHarness(t, 2)
	for i := 0; i < 2; i++ {
		if resp := h.do(http.MethodGet, "/auth/login", nil, nil); resp.StatusCode != http.StatusFound {
			t.Fatalf("login %d = %d", i, resp.StatusCode)
		}
	}
	resp := h.do(http.MethodGet, "/auth/login", nil, nil)
	if resp.StatusCode != http.StatusTooManyRequests || resp.Header.Get("Retry-After") == "" {
		t.Fatalf("third login = %d", resp.StatusCode)
	}
}

func mustQuery(t *testing.T, raw, key string) string {
	t.Helper()
	u, err := url.Parse(raw)
	if err != nil {
		t.Fatal(err)
	}
	return u.Query().Get(key)
}
