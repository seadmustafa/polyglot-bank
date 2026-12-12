// Package session keeps browser sessions and in-flight logins server-side.
//
// The browser only ever holds an opaque random id. The stored key is an HMAC of that id, and the
// value is encrypted with AES-256-GCM, so a dump of Valkey yields neither usable session ids nor
// readable tokens.
package session

import (
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"time"
)

// ErrNotFound means the session or login does not exist, has expired, or failed to decrypt.
var ErrNotFound = errors.New("session: not found")

// Session is everything the gateway knows about a signed-in browser.
type Session struct {
	Subject         string    `json:"sub"`
	Email           string    `json:"email,omitempty"`
	Name            string    `json:"name,omitempty"`
	Roles           []string  `json:"roles,omitempty"`
	AccessToken     string    `json:"at"`
	RefreshToken    string    `json:"rt,omitempty"`
	IDToken         string    `json:"idt,omitempty"`
	AccessExpiresAt time.Time `json:"atExp"`
	CSRFToken       string    `json:"csrf"`
	CreatedAt       time.Time `json:"created"`
}

// PendingLogin is the state kept between redirecting to the identity provider and its callback.
type PendingLogin struct {
	CodeVerifier string `json:"verifier"`
	Nonce        string `json:"nonce"`
	ReturnTo     string `json:"returnTo"`
}

// KV is the minimal key-value contract the store needs; Valkey in production, memory in tests.
type KV interface {
	Set(ctx context.Context, key string, value []byte, ttl time.Duration) error
	Get(ctx context.Context, key string) ([]byte, error)
	GetDel(ctx context.Context, key string) ([]byte, error)
	Del(ctx context.Context, key string) error
	Expire(ctx context.Context, key string, ttl time.Duration) error
	Ping(ctx context.Context) error
}

// Store encrypts and stores sessions and pending logins.
type Store struct {
	kv      KV
	aead    cipher.AEAD
	hashKey []byte
}

// NewStore derives separate encryption and hashing keys from one secret.
func NewStore(kv KV, secret string) (*Store, error) {
	if len(secret) < 32 {
		return nil, errors.New("session: secret must be at least 32 characters")
	}
	encKey := derive(secret, "polyglot-bank/session/encryption")
	block, err := aes.NewCipher(encKey)
	if err != nil {
		return nil, fmt.Errorf("session: cipher: %w", err)
	}
	aead, err := cipher.NewGCM(block)
	if err != nil {
		return nil, fmt.Errorf("session: gcm: %w", err)
	}
	return &Store{kv: kv, aead: aead, hashKey: derive(secret, "polyglot-bank/session/key-hash")}, nil
}

// NewID returns a 256-bit random identifier, URL-safe.
func NewID() (string, error) {
	return RandomToken(32)
}

// RandomToken returns n random bytes, base64url-encoded without padding.
func RandomToken(n int) (string, error) {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		return "", fmt.Errorf("session: random: %w", err)
	}
	return base64.RawURLEncoding.EncodeToString(b), nil
}

// Save stores a session under its id for ttl.
func (s *Store) Save(ctx context.Context, id string, sess *Session, ttl time.Duration) error {
	return s.put(ctx, s.key("s", id), sess, ttl)
}

// Load returns the session for id, or ErrNotFound.
func (s *Store) Load(ctx context.Context, id string) (*Session, error) {
	var sess Session
	if err := s.get(ctx, s.key("s", id), &sess, false); err != nil {
		return nil, err
	}
	return &sess, nil
}

// Touch extends the idle expiry of a session.
func (s *Store) Touch(ctx context.Context, id string, ttl time.Duration) error {
	return s.kv.Expire(ctx, s.key("s", id), ttl)
}

// Delete removes a session.
func (s *Store) Delete(ctx context.Context, id string) error {
	return s.kv.Del(ctx, s.key("s", id))
}

// PutLogin records an in-flight login under its OAuth state value.
func (s *Store) PutLogin(ctx context.Context, state string, p PendingLogin, ttl time.Duration) error {
	return s.put(ctx, s.key("l", state), p, ttl)
}

// TakeLogin returns and deletes an in-flight login, so each state value works exactly once.
func (s *Store) TakeLogin(ctx context.Context, state string) (PendingLogin, error) {
	var p PendingLogin
	err := s.get(ctx, s.key("l", state), &p, true)
	return p, err
}

// Ping checks the backing store.
func (s *Store) Ping(ctx context.Context) error { return s.kv.Ping(ctx) }

func (s *Store) key(kind, id string) string {
	mac := hmac.New(sha256.New, s.hashKey)
	mac.Write([]byte(kind + ":" + id))
	return "pb:gw:" + kind + ":" + hex.EncodeToString(mac.Sum(nil))
}

func (s *Store) put(ctx context.Context, key string, v any, ttl time.Duration) error {
	plain, err := json.Marshal(v)
	if err != nil {
		return fmt.Errorf("session: encode: %w", err)
	}
	nonce := make([]byte, s.aead.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return fmt.Errorf("session: nonce: %w", err)
	}
	// The key is bound as associated data, so a value copied under another key fails to open.
	sealed := s.aead.Seal(nonce, nonce, plain, []byte(key))
	return s.kv.Set(ctx, key, sealed, ttl)
}

func (s *Store) get(ctx context.Context, key string, v any, del bool) error {
	var (
		sealed []byte
		err    error
	)
	if del {
		sealed, err = s.kv.GetDel(ctx, key)
	} else {
		sealed, err = s.kv.Get(ctx, key)
	}
	if err != nil {
		return err
	}
	ns := s.aead.NonceSize()
	if len(sealed) < ns {
		return ErrNotFound
	}
	plain, err := s.aead.Open(nil, sealed[:ns], sealed[ns:], []byte(key))
	if err != nil {
		return ErrNotFound
	}
	if err := json.Unmarshal(plain, v); err != nil {
		return ErrNotFound
	}
	return nil
}

func derive(secret, purpose string) []byte {
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write([]byte(purpose))
	return mac.Sum(nil)
}
