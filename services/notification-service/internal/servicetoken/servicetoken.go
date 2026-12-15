// Package servicetoken fetches and caches the service's own client-credentials access token.
package servicetoken

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

// refreshMargin renews a token this long before it expires.
const refreshMargin = 30 * time.Second

// Source returns valid access tokens for one confidential client.
type Source struct {
	TokenURL     string
	ClientID     string
	ClientSecret string
	HTTP         *http.Client
	Now          func() time.Time

	mu        sync.Mutex
	token     string
	refreshAt time.Time
}

// Token returns a cached token, or fetches a new one when it is close to expiry.
func (s *Source) Token(ctx context.Context) (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.token != "" && s.Now().Before(s.refreshAt) {
		return s.token, nil
	}
	if s.ClientSecret == "" {
		return "", errors.New("service client secret is not configured")
	}
	form := url.Values{"grant_type": {"client_credentials"}, "client_id": {s.ClientID}, "client_secret": {s.ClientSecret}}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, s.TokenURL, strings.NewReader(form.Encode()))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	res, err := s.HTTP.Do(req)
	if err != nil {
		return "", fmt.Errorf("token endpoint unavailable: %w", err)
	}
	defer func() { _ = res.Body.Close() }()
	if res.StatusCode != http.StatusOK {
		return "", fmt.Errorf("token endpoint answered %d", res.StatusCode)
	}
	var body struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   int64  `json:"expires_in"`
	}
	if err := json.NewDecoder(res.Body).Decode(&body); err != nil || body.AccessToken == "" {
		return "", errors.New("token endpoint returned no access token")
	}
	if body.ExpiresIn <= 0 {
		body.ExpiresIn = 60
	}
	s.token = body.AccessToken
	s.refreshAt = s.Now().Add(time.Duration(body.ExpiresIn)*time.Second - refreshMargin)
	return s.token, nil
}

// Invalidate drops the cached token, for example after a 401.
func (s *Source) Invalidate() {
	s.mu.Lock()
	s.token = ""
	s.mu.Unlock()
}
