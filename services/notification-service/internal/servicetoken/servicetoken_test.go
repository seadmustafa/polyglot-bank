package servicetoken

import (
	"context"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func TestTokensAreCachedUntilShortlyBeforeExpiry(t *testing.T) {
	var calls atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if err := r.ParseForm(); err != nil || r.Form.Get("grant_type") != "client_credentials" || r.Form.Get("client_id") != "pb-notification" {
			http.Error(w, "bad request", http.StatusBadRequest)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"access_token":"tok","expires_in":300}`))
	}))
	defer srv.Close()
	now := time.Unix(0, 0)
	s := &Source{TokenURL: srv.URL, ClientID: "pb-notification", ClientSecret: "s", HTTP: srv.Client(), Now: func() time.Time { return now }}

	for i := 0; i < 3; i++ {
		if tok, err := s.Token(context.Background()); err != nil || tok != "tok" {
			t.Fatalf("token %q %v", tok, err)
		}
	}
	now = now.Add(280 * time.Second)
	_, _ = s.Token(context.Background())
	s.Invalidate()
	_, _ = s.Token(context.Background())
	if calls.Load() != 3 {
		t.Fatalf("token endpoint called %d times, want 3", calls.Load())
	}
}

func TestErrors(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		w.WriteHeader(http.StatusServiceUnavailable)
	}))
	defer srv.Close()
	now := func() time.Time { return time.Unix(0, 0) }
	if _, err := (&Source{TokenURL: srv.URL, ClientSecret: "s", HTTP: srv.Client(), Now: now}).Token(context.Background()); err == nil {
		t.Fatal("expected an error for 503")
	}
	if _, err := (&Source{TokenURL: srv.URL, HTTP: srv.Client(), Now: now}).Token(context.Background()); err == nil {
		t.Fatal("expected an error without a secret")
	}
	empty := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write([]byte(`{}`)) }))
	defer empty.Close()
	if _, err := (&Source{TokenURL: empty.URL, ClientSecret: "s", HTTP: empty.Client(), Now: now}).Token(context.Background()); err == nil {
		t.Fatal("expected an error without access_token")
	}
	if _, err := (&Source{TokenURL: "http://127.0.0.1:1", ClientSecret: "s", HTTP: http.DefaultClient, Now: now}).Token(context.Background()); err == nil {
		t.Fatal("expected an error when unreachable")
	}
}
