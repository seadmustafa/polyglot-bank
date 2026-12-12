package oidc_test

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"errors"
	"net/url"
	"strings"
	"testing"
	"time"

	"github.com/go-jose/go-jose/v4"
	"github.com/go-jose/go-jose/v4/jwt"

	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/oidc"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/oidc/oidctest"
)

func newClient(p *oidctest.Provider) *oidc.Client {
	return oidc.New(oidc.Config{
		Endpoints: oidc.Endpoints{
			Issuer: p.Issuer, AuthURL: p.Issuer + "/auth", TokenURL: p.Issuer + "/token",
			JWKSURL: p.Issuer + "/certs", EndSession: p.Issuer + "/logout",
		},
		ClientID: p.ClientID, ClientSecret: "client-secret",
		RedirectURL: "http://app/auth/callback", APIAudience: p.Audience,
	}, nil)
}

func grant() oidctest.Grant {
	return oidctest.Grant{Subject: "user-1", Email: "ada@example.com", Name: "Ada", Roles: []string{"customer"}, Nonce: "n-1", Verifier: "verifier-1"}
}

func TestAuthCodeURLUsesPKCE(t *testing.T) {
	p := oidctest.New(t)
	u, err := url.Parse(newClient(p).AuthCodeURL("st", "no", "verifier-1"))
	if err != nil {
		t.Fatal(err)
	}
	q := u.Query()
	if q.Get("code_challenge_method") != "S256" || q.Get("code_challenge") != oidc.S256Challenge("verifier-1") {
		t.Errorf("missing PKCE: %v", q)
	}
	if q.Get("state") != "st" || q.Get("nonce") != "no" || q.Get("response_type") != "code" {
		t.Errorf("query = %v", q)
	}
	if strings.Contains(u.String(), "verifier-1") {
		t.Error("the verifier must never leave the server")
	}
}

func TestExchangeAndVerifyLogin(t *testing.T) {
	p := oidctest.New(t)
	c := newClient(p)
	p.AddCode("code-1", grant())

	tokens, err := c.Exchange(context.Background(), "code-1", "verifier-1")
	if err != nil {
		t.Fatalf("Exchange: %v", err)
	}
	id, err := c.VerifyLogin(context.Background(), tokens, "n-1")
	if err != nil {
		t.Fatalf("VerifyLogin: %v", err)
	}
	if id.Subject != "user-1" || id.Email != "ada@example.com" || id.Roles[0] != "customer" {
		t.Fatalf("identity = %+v", id)
	}
}

func TestExchangeRejectsWrongVerifierAndReusedCode(t *testing.T) {
	p := oidctest.New(t)
	c := newClient(p)
	p.AddCode("code-1", grant())

	if _, err := c.Exchange(context.Background(), "code-1", "wrong"); !errors.Is(err, oidc.ErrTokenRejected) {
		t.Errorf("wrong verifier: %v", err)
	}
	if _, err := c.Exchange(context.Background(), "code-1", "verifier-1"); !errors.Is(err, oidc.ErrTokenRejected) {
		t.Errorf("reused code: %v", err)
	}
}

func TestVerifyLoginRejectsNonceMismatch(t *testing.T) {
	p := oidctest.New(t)
	c := newClient(p)
	p.AddCode("code-1", grant())
	tokens, _ := c.Exchange(context.Background(), "code-1", "verifier-1")

	if _, err := c.VerifyLogin(context.Background(), tokens, "other-nonce"); !errors.Is(err, oidc.ErrTokenRejected) {
		t.Fatalf("nonce mismatch accepted: %v", err)
	}
}

func TestVerifyAccessRejectsBadTokens(t *testing.T) {
	p := oidctest.New(t)
	c := newClient(p)
	now := time.Now()
	valid := jwt.Claims{Issuer: p.Issuer, Subject: "u", Audience: jwt.Audience{p.Audience}, Expiry: jwt.NewNumericDate(now.Add(time.Minute))}
	azp := map[string]any{"azp": p.ClientID}

	otherKey, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	forger, _ := jose.NewSigner(jose.SigningKey{Algorithm: jose.ES256, Key: jose.JSONWebKey{Key: otherKey, KeyID: "test-key"}}, nil)
	forged, _ := jwt.Signed(forger).Claims(valid).Claims(azp).Serialize()

	cases := map[string]string{
		"forged signature": forged,
		"wrong issuer":     p.Sign(withIssuer(valid, "https://evil.example"), azp),
		"wrong audience":   p.Sign(withAudience(valid, "account"), azp),
		"expired":          p.Sign(withExpiry(valid, now.Add(-time.Hour)), azp),
		"other client":     p.Sign(valid, map[string]any{"azp": "someone-else"}),
		"not a jwt":        "abc.def.ghi",
	}
	for name, raw := range cases {
		t.Run(name, func(t *testing.T) {
			if _, _, err := c.VerifyAccess(context.Background(), raw); !errors.Is(err, oidc.ErrTokenRejected) {
				t.Fatalf("accepted: %v", err)
			}
		})
	}
	if _, sub, err := c.VerifyAccess(context.Background(), p.Sign(valid, azp)); err != nil || sub != "u" {
		t.Fatalf("valid token rejected: %v", err)
	}
}

func TestRefresh(t *testing.T) {
	p := oidctest.New(t)
	c := newClient(p)
	p.AddCode("code-1", grant())
	first, _ := c.Exchange(context.Background(), "code-1", "verifier-1")

	second, err := c.Refresh(context.Background(), first.RefreshToken)
	if err != nil || second.AccessToken == "" {
		t.Fatalf("Refresh: %v", err)
	}
	if _, err := c.Refresh(context.Background(), first.RefreshToken); !errors.Is(err, oidc.ErrTokenRejected) {
		t.Fatalf("rotated refresh token reused: %v", err)
	}
}

func TestEndSessionURL(t *testing.T) {
	p := oidctest.New(t)
	u, _ := url.Parse(newClient(p).EndSessionURL("idt", "http://app/"))
	if u.Query().Get("id_token_hint") != "idt" || u.Query().Get("post_logout_redirect_uri") != "http://app/" {
		t.Fatalf("end session = %s", u)
	}
}

func withIssuer(c jwt.Claims, iss string) jwt.Claims    { c.Issuer = iss; return c }
func withAudience(c jwt.Claims, aud string) jwt.Claims  { c.Audience = jwt.Audience{aud}; return c }
func withExpiry(c jwt.Claims, exp time.Time) jwt.Claims { c.Expiry = jwt.NewNumericDate(exp); return c }
