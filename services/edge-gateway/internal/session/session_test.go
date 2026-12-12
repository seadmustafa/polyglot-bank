package session

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"

	"github.com/alicebob/miniredis/v2"
	"github.com/redis/go-redis/v9"
)

// Not a real secret: any 32+ character string works for tests.
var secret = strings.Repeat("t", 32)

func newStore(t *testing.T, kv KV) *Store {
	t.Helper()
	s, err := NewStore(kv, secret)
	if err != nil {
		t.Fatalf("NewStore: %v", err)
	}
	return s
}

func backends(t *testing.T) map[string]KV {
	t.Helper()
	mr := miniredis.RunT(t)
	return map[string]KV{
		"memory": NewMemoryKV(),
		"valkey": NewValkeyKV(redis.NewClient(&redis.Options{Addr: mr.Addr()})),
	}
}

func TestSessionRoundTrip(t *testing.T) {
	for name, kv := range backends(t) {
		t.Run(name, func(t *testing.T) {
			s := newStore(t, kv)
			ctx := context.Background()
			in := &Session{Subject: "user-1", Email: "a@b.c", Roles: []string{"customer"}, AccessToken: "at", CSRFToken: "csrf"}

			if err := s.Save(ctx, "id-1", in, time.Minute); err != nil {
				t.Fatalf("Save: %v", err)
			}
			out, err := s.Load(ctx, "id-1")
			if err != nil {
				t.Fatalf("Load: %v", err)
			}
			if out.Subject != "user-1" || out.AccessToken != "at" || out.Roles[0] != "customer" {
				t.Fatalf("loaded %+v", out)
			}

			if err := s.Delete(ctx, "id-1"); err != nil {
				t.Fatalf("Delete: %v", err)
			}
			if _, err := s.Load(ctx, "id-1"); !errors.Is(err, ErrNotFound) {
				t.Fatalf("after delete: %v", err)
			}
		})
	}
}

func TestStoredValueIsEncryptedAndKeyIsHashed(t *testing.T) {
	mr := miniredis.RunT(t)
	s := newStore(t, NewValkeyKV(redis.NewClient(&redis.Options{Addr: mr.Addr()})))

	if err := s.Save(context.Background(), "raw-session-id", &Session{AccessToken: "secret-token"}, time.Minute); err != nil {
		t.Fatalf("Save: %v", err)
	}
	keys := mr.Keys()
	if len(keys) != 1 {
		t.Fatalf("keys = %v", keys)
	}
	if strings.Contains(keys[0], "raw-session-id") {
		t.Errorf("key leaks the session id: %s", keys[0])
	}
	value, _ := mr.Get(keys[0])
	if strings.Contains(value, "secret-token") {
		t.Errorf("value is stored in clear text")
	}
}

func TestTamperedOrForeignValuesAreRejected(t *testing.T) {
	kv := NewMemoryKV()
	ctx := context.Background()
	s := newStore(t, kv)
	_ = s.Save(ctx, "a", &Session{Subject: "alice"}, time.Minute)

	// A value moved under another key must not decrypt (the key is authenticated).
	stolen, _ := kv.Get(ctx, s.key("s", "a"))
	_ = kv.Set(ctx, s.key("s", "b"), stolen, time.Minute)
	if _, err := s.Load(ctx, "b"); !errors.Is(err, ErrNotFound) {
		t.Errorf("moved value accepted: %v", err)
	}

	// A store with another secret cannot read it.
	other, _ := NewStore(kv, strings.Repeat("x", 32))
	if _, err := other.Load(ctx, "a"); !errors.Is(err, ErrNotFound) {
		t.Errorf("foreign secret accepted: %v", err)
	}
}

func TestLoginIsSingleUse(t *testing.T) {
	for name, kv := range backends(t) {
		t.Run(name, func(t *testing.T) {
			s := newStore(t, kv)
			ctx := context.Background()
			_ = s.PutLogin(ctx, "state", PendingLogin{CodeVerifier: "v", Nonce: "n", ReturnTo: "/"}, time.Minute)

			got, err := s.TakeLogin(ctx, "state")
			if err != nil || got.CodeVerifier != "v" {
				t.Fatalf("first take: %+v %v", got, err)
			}
			if _, err := s.TakeLogin(ctx, "state"); !errors.Is(err, ErrNotFound) {
				t.Fatalf("second take: %v", err)
			}
		})
	}
}

func TestMemoryExpiryAndTouch(t *testing.T) {
	kv := NewMemoryKV()
	now := time.Unix(1000, 0)
	kv.now = func() time.Time { return now }
	s := newStore(t, kv)
	ctx := context.Background()
	_ = s.Save(ctx, "id", &Session{Subject: "u"}, time.Minute)

	now = now.Add(50 * time.Second)
	_ = s.Touch(ctx, "id", time.Minute)
	now = now.Add(50 * time.Second)
	if _, err := s.Load(ctx, "id"); err != nil {
		t.Fatalf("touched session expired early: %v", err)
	}
	now = now.Add(2 * time.Minute)
	if _, err := s.Load(ctx, "id"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expired session still loads: %v", err)
	}
}

func TestRandomTokensAreUniqueAndLongEnough(t *testing.T) {
	a, _ := NewID()
	b, _ := NewID()
	if a == b || len(a) < 43 {
		t.Fatalf("weak ids: %q %q", a, b)
	}
	if _, err := NewStore(NewMemoryKV(), "short"); err == nil {
		t.Fatal("short secret accepted")
	}
}
