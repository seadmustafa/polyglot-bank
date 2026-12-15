package contacts

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"testing"
)

type fakeTokens struct {
	err         error
	invalidated bool
}

func (f *fakeTokens) Token(context.Context) (string, error) { return "svc", f.err }
func (f *fakeTokens) Invalidate()                           { f.invalidated = true }

func TestLookup(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer svc" {
			w.WriteHeader(http.StatusForbidden)
			return
		}
		switch r.URL.Path {
		case "/internal/v1/customers/c1/contact":
			_, _ = w.Write([]byte(`{"displayName":"Ada","email":"ada@example.com"}`))
		case "/internal/v1/customers/missing/contact":
			w.WriteHeader(http.StatusNotFound)
		case "/internal/v1/customers/expired/contact":
			w.WriteHeader(http.StatusUnauthorized)
		case "/internal/v1/customers/garbled/contact":
			_, _ = w.Write([]byte(`{`))
		default:
			w.WriteHeader(http.StatusInternalServerError)
		}
	}))
	defer srv.Close()
	tokens := &fakeTokens{}
	d := &Directory{BaseURL: srv.URL, Tokens: tokens, HTTP: srv.Client()}
	ctx := context.Background()

	c, err := d.Lookup(ctx, "c1")
	if err != nil || c.Email != "ada@example.com" || c.DisplayName != "Ada" {
		t.Fatalf("lookup: %+v %v", c, err)
	}
	if _, err := d.Lookup(ctx, "missing"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("want not found, got %v", err)
	}
	if _, err := d.Lookup(ctx, "expired"); err == nil || !tokens.invalidated {
		t.Fatalf("401 must invalidate the token: %v", err)
	}
	if _, err := d.Lookup(ctx, "garbled"); err == nil {
		t.Fatal("garbled body must fail")
	}
	if _, err := d.Lookup(ctx, "boom"); err == nil {
		t.Fatal("500 must fail")
	}
	tokens.err = errors.New("no token")
	if _, err := d.Lookup(ctx, "c1"); err == nil {
		t.Fatal("missing token must fail")
	}
	broken := &Directory{BaseURL: "http://127.0.0.1:1", Tokens: &fakeTokens{}, HTTP: http.DefaultClient}
	if _, err := broken.Lookup(ctx, "c1"); err == nil {
		t.Fatal("unreachable service must fail")
	}
}
