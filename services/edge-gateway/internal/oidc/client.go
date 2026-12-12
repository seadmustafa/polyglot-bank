// Package oidc implements the confidential-client side of OpenID Connect: the authorization
// code flow with PKCE, token refresh, and verification of ID and access tokens against the
// provider's published keys.
package oidc

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/go-jose/go-jose/v4"
	"github.com/go-jose/go-jose/v4/jwt"
)

// Endpoints locate the provider. Browser-facing and back-channel URLs may differ.
type Endpoints struct {
	Issuer     string
	AuthURL    string
	TokenURL   string
	JWKSURL    string
	EndSession string
}

// Config identifies this client to the provider.
type Config struct {
	Endpoints    Endpoints
	ClientID     string
	ClientSecret string
	RedirectURL  string
	APIAudience  string
}

// Tokens is a token endpoint response.
type Tokens struct {
	AccessToken  string `json:"access_token"`
	RefreshToken string `json:"refresh_token"`
	IDToken      string `json:"id_token"`
	TokenType    string `json:"token_type"`
	ExpiresIn    int    `json:"expires_in"`
}

// Identity is what the gateway keeps about a verified user.
type Identity struct {
	Subject string
	Email   string
	Name    string
	Roles   []string
}

// ErrTokenRejected marks an invalid code, refresh token or token signature.
var ErrTokenRejected = errors.New("oidc: token rejected")

const (
	clockSkew       = 30 * time.Second
	jwksMinInterval = 30 * time.Second
)

// Client talks to the provider. It is safe for concurrent use.
type Client struct {
	cfg  Config
	http *http.Client
	now  func() time.Time

	mu         sync.Mutex
	keys       jose.JSONWebKeySet
	keysLoaded time.Time
}

// New returns a client with a bounded HTTP timeout.
func New(cfg Config, httpClient *http.Client) *Client {
	if httpClient == nil {
		httpClient = &http.Client{Timeout: 5 * time.Second}
	}
	return &Client{cfg: cfg, http: httpClient, now: time.Now}
}

// AuthCodeURL builds the authorization request for the code flow with PKCE (S256).
func (c *Client) AuthCodeURL(state, nonce, codeVerifier string) string {
	q := url.Values{
		"response_type":         {"code"},
		"client_id":             {c.cfg.ClientID},
		"redirect_uri":          {c.cfg.RedirectURL},
		"scope":                 {"openid profile email"},
		"state":                 {state},
		"nonce":                 {nonce},
		"code_challenge":        {S256Challenge(codeVerifier)},
		"code_challenge_method": {"S256"},
	}
	return c.cfg.Endpoints.AuthURL + "?" + q.Encode()
}

// EndSessionURL builds the RP-initiated logout URL.
func (c *Client) EndSessionURL(idToken, postLogoutRedirect string) string {
	q := url.Values{"client_id": {c.cfg.ClientID}, "post_logout_redirect_uri": {postLogoutRedirect}}
	if idToken != "" {
		q.Set("id_token_hint", idToken)
	}
	return c.cfg.Endpoints.EndSession + "?" + q.Encode()
}

// S256Challenge derives the PKCE code challenge from a verifier.
func S256Challenge(verifier string) string {
	sum := sha256.Sum256([]byte(verifier))
	return base64.RawURLEncoding.EncodeToString(sum[:])
}

// Exchange trades an authorization code for tokens.
func (c *Client) Exchange(ctx context.Context, code, codeVerifier string) (*Tokens, error) {
	return c.token(ctx, url.Values{
		"grant_type":    {"authorization_code"},
		"code":          {code},
		"redirect_uri":  {c.cfg.RedirectURL},
		"code_verifier": {codeVerifier},
	})
}

// Refresh trades a refresh token for new tokens.
func (c *Client) Refresh(ctx context.Context, refreshToken string) (*Tokens, error) {
	return c.token(ctx, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refreshToken}})
}

func (c *Client) token(ctx context.Context, form url.Values) (*Tokens, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.cfg.Endpoints.TokenURL, strings.NewReader(form.Encode()))
	if err != nil {
		return nil, err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.Header.Set("Accept", "application/json")
	req.SetBasicAuth(url.QueryEscape(c.cfg.ClientID), url.QueryEscape(c.cfg.ClientSecret))

	resp, err := c.http.Do(req)
	if err != nil {
		return nil, fmt.Errorf("oidc: token endpoint: %w", err)
	}
	defer func() { _ = resp.Body.Close() }()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 1<<20))
	if err != nil {
		return nil, fmt.Errorf("oidc: token response: %w", err)
	}
	if resp.StatusCode == http.StatusBadRequest || resp.StatusCode == http.StatusUnauthorized {
		return nil, ErrTokenRejected
	}
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("oidc: token endpoint returned %d", resp.StatusCode)
	}
	var t Tokens
	if err := json.Unmarshal(body, &t); err != nil {
		return nil, fmt.Errorf("oidc: token response: %w", err)
	}
	if t.AccessToken == "" || !strings.EqualFold(t.TokenType, "bearer") {
		return nil, ErrTokenRejected
	}
	return &t, nil
}

type idClaims struct {
	Nonce             string `json:"nonce"`
	Email             string `json:"email"`
	Name              string `json:"name"`
	PreferredUsername string `json:"preferred_username"`
	AuthorizedParty   string `json:"azp"`
}

type accessClaims struct {
	AuthorizedParty string `json:"azp"`
	RealmAccess     struct {
		Roles []string `json:"roles"`
	} `json:"realm_access"`
}

// VerifyLogin checks the ID token (signature, issuer, audience, expiry, nonce) and the access
// token (signature, issuer, API audience, expiry, same subject), and returns the identity.
func (c *Client) VerifyLogin(ctx context.Context, t *Tokens, nonce string) (*Identity, error) {
	if t.IDToken == "" {
		return nil, ErrTokenRejected
	}
	var std jwt.Claims
	var id idClaims
	if err := c.verify(ctx, t.IDToken, c.cfg.ClientID, &std, &id); err != nil {
		return nil, err
	}
	if subtle.ConstantTimeCompare([]byte(id.Nonce), []byte(nonce)) != 1 {
		return nil, fmt.Errorf("%w: nonce mismatch", ErrTokenRejected)
	}
	if len(std.Audience) > 1 && id.AuthorizedParty != c.cfg.ClientID {
		return nil, fmt.Errorf("%w: unexpected authorized party", ErrTokenRejected)
	}

	roles, sub, err := c.VerifyAccess(ctx, t.AccessToken)
	if err != nil {
		return nil, err
	}
	if sub != std.Subject {
		return nil, fmt.Errorf("%w: subject mismatch", ErrTokenRejected)
	}
	name := id.Name
	if name == "" {
		name = id.PreferredUsername
	}
	return &Identity{Subject: std.Subject, Email: id.Email, Name: name, Roles: roles}, nil
}

// VerifyAccess checks an access token meant for the API and returns its realm roles and subject.
func (c *Client) VerifyAccess(ctx context.Context, raw string) ([]string, string, error) {
	var std jwt.Claims
	var ac accessClaims
	if err := c.verify(ctx, raw, c.cfg.APIAudience, &std, &ac); err != nil {
		return nil, "", err
	}
	if ac.AuthorizedParty != c.cfg.ClientID {
		return nil, "", fmt.Errorf("%w: access token issued to another client", ErrTokenRejected)
	}
	return ac.RealmAccess.Roles, std.Subject, nil
}

// ExpiresAt reads the expiry of a token without trusting it; callers verify tokens separately.
func ExpiresAt(t *Tokens, now time.Time) time.Time {
	return now.Add(time.Duration(t.ExpiresIn) * time.Second)
}

func (c *Client) verify(ctx context.Context, raw, audience string, std *jwt.Claims, extra any) error {
	tok, err := jwt.ParseSigned(raw, []jose.SignatureAlgorithm{jose.RS256, jose.PS256, jose.ES256})
	if err != nil || len(tok.Headers) != 1 {
		return fmt.Errorf("%w: malformed", ErrTokenRejected)
	}
	key, err := c.key(ctx, tok.Headers[0].KeyID)
	if err != nil {
		return err
	}
	if err := tok.Claims(key.Key, std, extra); err != nil {
		return fmt.Errorf("%w: signature", ErrTokenRejected)
	}
	if std.Subject == "" {
		return fmt.Errorf("%w: no subject", ErrTokenRejected)
	}
	err = std.ValidateWithLeeway(jwt.Expected{
		Issuer:      c.cfg.Endpoints.Issuer,
		AnyAudience: jwt.Audience{audience},
		Time:        c.now(),
	}, clockSkew)
	if err != nil {
		return fmt.Errorf("%w: %v", ErrTokenRejected, err)
	}
	if std.Expiry == nil {
		return fmt.Errorf("%w: no expiry", ErrTokenRejected)
	}
	return nil
}

// key finds the signing key by id, refetching the key set (at most every 30 s) when a key
// rotates.
func (c *Client) key(ctx context.Context, kid string) (*jose.JSONWebKey, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if k := c.lookup(kid); k != nil {
		return k, nil
	}
	if !c.keysLoaded.IsZero() && c.now().Sub(c.keysLoaded) < jwksMinInterval {
		return nil, fmt.Errorf("%w: unknown key", ErrTokenRejected)
	}
	if err := c.fetchKeys(ctx); err != nil {
		return nil, err
	}
	if k := c.lookup(kid); k != nil {
		return k, nil
	}
	return nil, fmt.Errorf("%w: unknown key", ErrTokenRejected)
}

func (c *Client) lookup(kid string) *jose.JSONWebKey {
	for _, k := range c.keys.Key(kid) {
		if k.Use == "" || k.Use == "sig" {
			return &k
		}
	}
	return nil
}

func (c *Client) fetchKeys(ctx context.Context) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, c.cfg.Endpoints.JWKSURL, nil)
	if err != nil {
		return err
	}
	resp, err := c.http.Do(req)
	if err != nil {
		return fmt.Errorf("oidc: jwks: %w", err)
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("oidc: jwks returned %d", resp.StatusCode)
	}
	var set jose.JSONWebKeySet
	if err := json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&set); err != nil {
		return fmt.Errorf("oidc: jwks: %w", err)
	}
	c.keys = set
	c.keysLoaded = c.now()
	return nil
}
