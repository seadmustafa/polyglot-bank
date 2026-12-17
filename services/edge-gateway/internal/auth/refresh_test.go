package auth_test

import (
	"context"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
	"time"

	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/auth"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/oidc"
)

// get sends a signed-in GET straight to a handler. Unlike harness.do it shares nothing between
// calls, so many can run at once.
func (h *harness) get(handler http.Handler, target string) int {
	req := httptest.NewRequest(http.MethodGet, target, nil)
	for _, c := range h.cookies {
		req.AddCookie(c)
	}
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	return rec.Code
}

// The identity provider refuses a refresh token that was already used, as Keycloak does with
// refresh token rotation. A page load fires several API calls at once; once the access token is
// near expiry, each of them would refresh with the same token, and the refused ones used to end
// the customer's session.
func TestConcurrentRequestsShareOneRefresh(t *testing.T) {
	h := newHarness(t, 100)
	h.login("/", 10*time.Second) // inside the refresh margin, so every request must refresh

	const calls = 20
	codes := make([]int, calls)
	var wg sync.WaitGroup
	for i := range calls {
		wg.Go(func() { codes[i] = h.get(h.handler, "/v1/accounts") })
	}
	wg.Wait()

	for i, code := range codes {
		if code != http.StatusOK {
			t.Fatalf("request %d = %d, want 200", i, code)
		}
	}
	if h.sessionInfo()["authenticated"] != true {
		t.Fatal("concurrent refreshes ended the session")
	}
}

// racingProvider lets another replica win the refresh while this one's refresh is on the wire.
type racingProvider struct {
	auth.Provider
	once   sync.Once
	before func()
}

func (p *racingProvider) Refresh(ctx context.Context, refreshToken string) (*oidc.Tokens, error) {
	p.once.Do(p.before)
	return p.Provider.Refresh(ctx, refreshToken)
}

func TestRefreshLostToAnotherReplicaKeepsTheSession(t *testing.T) {
	h := newHarness(t, 100)
	h.login("/", 10*time.Second)

	// Replica B starts refreshing with the session's refresh token; before its call reaches the
	// provider, replica A refreshes the same session and stores the rotated tokens. B's call is
	// refused, and B must pick up A's tokens instead of signing the customer out.
	other := h.handler
	b := h.replica(100, func(p auth.Provider) auth.Provider {
		return &racingProvider{Provider: p, before: func() {
			if code := h.get(other, "/v1/accounts"); code != http.StatusOK {
				t.Errorf("replica A = %d", code)
			}
		}}
	})
	if code := h.get(b, "/v1/accounts"); code != http.StatusOK {
		t.Fatalf("replica B = %d, want 200 with replica A's tokens", code)
	}
	if h.sessionInfo()["authenticated"] != true {
		t.Fatal("a lost refresh race ended the session")
	}
}

func TestRevokedRefreshStillEndsTheSessionAfterTheRaceWindow(t *testing.T) {
	h := newHarness(t, 100)
	h.login("/", 10*time.Second)
	h.provider.ForgetRefreshTokens()

	start := time.Now()
	if code := h.get(h.handler, "/v1/accounts"); code != http.StatusUnauthorized {
		t.Fatalf("status = %d, want 401", code)
	}
	if waited := time.Since(start); waited > 2*time.Second {
		t.Errorf("a revoked session took %v to end", waited)
	}
	if h.sessionInfo()["authenticated"] != false {
		t.Fatal("revoked session still active")
	}
}
