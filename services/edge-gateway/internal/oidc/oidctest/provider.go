// Package oidctest is a fake OpenID provider for tests: it serves a JWKS and a token endpoint
// and mints signed tokens on demand.
package oidctest

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
	"time"

	"github.com/go-jose/go-jose/v4"
	"github.com/go-jose/go-jose/v4/jwt"
)

// Provider is a running fake identity provider.
type Provider struct {
	Server   *httptest.Server
	Issuer   string
	ClientID string
	Audience string

	key    *ecdsa.PrivateKey
	signer jose.Signer

	mu         sync.Mutex
	codes      map[string]Grant // code -> grant
	refresh    map[string]Grant // refresh token -> grant
	TokenCalls int
}

// Grant describes the user and nonce a code or refresh token stands for.
type Grant struct {
	Subject  string
	Email    string
	Name     string
	Roles    []string
	Nonce    string
	Verifier string
	TTL      time.Duration
}

// New starts a provider; it shuts down with the test.
func New(t *testing.T) *Provider {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatalf("key: %v", err)
	}
	signer, err := jose.NewSigner(jose.SigningKey{Algorithm: jose.ES256, Key: jose.JSONWebKey{Key: key, KeyID: "test-key", Algorithm: "ES256", Use: "sig"}}, nil)
	if err != nil {
		t.Fatalf("signer: %v", err)
	}
	p := &Provider{ClientID: "pb-gateway", Audience: "polyglot-bank-api", key: key, signer: signer,
		codes: map[string]Grant{}, refresh: map[string]Grant{}}

	mux := http.NewServeMux()
	mux.HandleFunc("GET /certs", func(w http.ResponseWriter, _ *http.Request) {
		set := jose.JSONWebKeySet{Keys: []jose.JSONWebKey{{Key: &key.PublicKey, KeyID: "test-key", Algorithm: "ES256", Use: "sig"}}}
		_ = json.NewEncoder(w).Encode(set)
	})
	mux.HandleFunc("POST /token", p.token)
	p.Server = httptest.NewServer(mux)
	p.Issuer = p.Server.URL
	t.Cleanup(p.Server.Close)
	return p
}

// AddCode registers an authorization code.
func (p *Provider) AddCode(code string, g Grant) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.codes[code] = g
}

// ForgetRefreshTokens simulates revocation of every session at the provider.
func (p *Provider) ForgetRefreshTokens() {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.refresh = map[string]Grant{}
}

func (p *Provider) token(w http.ResponseWriter, r *http.Request) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.TokenCalls++
	if id, secret, ok := r.BasicAuth(); !ok || id != p.ClientID || secret != "client-secret" {
		http.Error(w, `{"error":"invalid_client"}`, http.StatusUnauthorized)
		return
	}
	_ = r.ParseForm()
	var g Grant
	var ok bool
	switch r.PostForm.Get("grant_type") {
	case "authorization_code":
		g, ok = p.codes[r.PostForm.Get("code")]
		delete(p.codes, r.PostForm.Get("code"))
		if ok && g.Verifier != "" && g.Verifier != r.PostForm.Get("code_verifier") {
			ok = false
		}
	case "refresh_token":
		g, ok = p.refresh[r.PostForm.Get("refresh_token")]
		delete(p.refresh, r.PostForm.Get("refresh_token"))
	}
	if !ok {
		http.Error(w, `{"error":"invalid_grant"}`, http.StatusBadRequest)
		return
	}
	if g.TTL == 0 {
		g.TTL = 5 * time.Minute
	}
	refresh := "rt-" + g.Subject + "-" + time.Now().Format(time.RFC3339Nano)
	p.refresh[refresh] = g
	_ = json.NewEncoder(w).Encode(map[string]any{
		"access_token":  p.AccessToken(g),
		"id_token":      p.IDToken(g),
		"refresh_token": refresh,
		"token_type":    "Bearer",
		"expires_in":    int(g.TTL.Seconds()),
	})
}

// IDToken signs an ID token for the grant.
func (p *Provider) IDToken(g Grant) string {
	return p.Sign(jwt.Claims{Issuer: p.Issuer, Subject: g.Subject, Audience: jwt.Audience{p.ClientID},
		Expiry: jwt.NewNumericDate(time.Now().Add(g.TTL)), IssuedAt: jwt.NewNumericDate(time.Now())},
		map[string]any{"nonce": g.Nonce, "email": g.Email, "name": g.Name, "azp": p.ClientID})
}

// AccessToken signs an access token for the grant.
func (p *Provider) AccessToken(g Grant) string {
	return p.Sign(jwt.Claims{Issuer: p.Issuer, Subject: g.Subject, Audience: jwt.Audience{p.Audience, "account"},
		Expiry: jwt.NewNumericDate(time.Now().Add(g.TTL)), IssuedAt: jwt.NewNumericDate(time.Now())},
		map[string]any{"azp": p.ClientID, "realm_access": map[string]any{"roles": g.Roles}})
}

// Sign signs arbitrary claims with the provider key.
func (p *Provider) Sign(std jwt.Claims, extra map[string]any) string {
	raw, err := jwt.Signed(p.signer).Claims(std).Claims(extra).Serialize()
	if err != nil {
		panic(err)
	}
	return raw
}
