// Package config loads the edge gateway's runtime configuration from the environment.
package config

import (
	"errors"
	"fmt"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"
)

// Config holds every setting the gateway reads at start-up.
type Config struct {
	ServiceName     string
	Version         string
	ListenAddr      string
	ShutdownTimeout time.Duration
	ReadTimeout     time.Duration
	WriteTimeout    time.Duration
	IdleTimeout     time.Duration

	OIDC OIDC

	// AppBaseURL is the browser-facing origin of the web app; the gateway is reached through it.
	AppBaseURL string

	ValkeyAddr     string
	ValkeyPassword string

	// SessionSecret derives the keys that encrypt sessions at rest and hash session ids.
	SessionSecret  string
	SessionIdleTTL time.Duration
	CookieSecure   bool

	// TrustProxyHeaders makes rate limiting key on X-Forwarded-For, set by our own nginx.
	TrustProxyHeaders bool
	RateLimitPerMin   int
	AuthRateLimitMin  int

	Upstreams Upstreams
}

// OIDC describes the identity provider. Keycloak serves the browser on a public URL and the
// gateway on an internal one, so the two bases are configured separately.
type OIDC struct {
	PublicBase   string // issuer and browser-facing endpoints
	InternalBase string // token and JWKS endpoints, reached from inside the network
	ClientID     string
	ClientSecret string
	APIAudience  string // audience the access token must carry for the services
}

// Issuer is the expected "iss" claim.
func (o OIDC) Issuer() string { return o.PublicBase }

// AuthURL is where the browser is sent to log in.
func (o OIDC) AuthURL() string { return o.PublicBase + "/protocol/openid-connect/auth" }

// EndSessionURL is where the browser is sent to log out of the identity provider.
func (o OIDC) EndSessionURL() string { return o.PublicBase + "/protocol/openid-connect/logout" }

// TokenURL is called by the gateway to exchange codes and refresh tokens.
func (o OIDC) TokenURL() string { return o.InternalBase + "/protocol/openid-connect/token" }

// JWKSURL serves the provider's signing keys.
func (o OIDC) JWKSURL() string { return o.InternalBase + "/protocol/openid-connect/certs" }

// Upstreams are the services the gateway proxies to.
type Upstreams struct {
	Customer string
	Ledger   string
}

// Load reads the configuration from environment variables and applies safe defaults.
func Load() (Config, error) {
	cfg := Config{
		ServiceName: getEnv("SERVICE_NAME", "edge-gateway"),
		Version:     getEnv("SERVICE_VERSION", "dev"),
		ListenAddr:  getEnv("LISTEN_ADDR", ":8080"),
		OIDC: OIDC{
			PublicBase:   strings.TrimRight(getEnv("OIDC_PUBLIC_BASE", "http://localhost:8180/realms/polyglot-bank"), "/"),
			ClientID:     getEnv("OIDC_CLIENT_ID", "pb-gateway"),
			ClientSecret: os.Getenv("OIDC_CLIENT_SECRET"),
			APIAudience:  getEnv("OIDC_API_AUDIENCE", "polyglot-bank-api"),
		},
		AppBaseURL:     strings.TrimRight(getEnv("APP_BASE_URL", "http://localhost:5173"), "/"),
		ValkeyAddr:     getEnv("VALKEY_ADDR", "localhost:6379"),
		ValkeyPassword: os.Getenv("VALKEY_PASSWORD"),
		SessionSecret:  os.Getenv("SESSION_SECRET"),
		Upstreams: Upstreams{
			Customer: strings.TrimRight(getEnv("UPSTREAM_CUSTOMER", "http://localhost:8081"), "/"),
			Ledger:   strings.TrimRight(getEnv("UPSTREAM_LEDGER", "http://localhost:8083"), "/"),
		},
	}
	cfg.OIDC.InternalBase = strings.TrimRight(getEnv("OIDC_INTERNAL_BASE", cfg.OIDC.PublicBase), "/")

	var err error
	durations := []struct {
		key      string
		fallback time.Duration
		dst      *time.Duration
	}{
		{"SHUTDOWN_TIMEOUT", 15 * time.Second, &cfg.ShutdownTimeout},
		{"HTTP_READ_TIMEOUT", 10 * time.Second, &cfg.ReadTimeout},
		{"HTTP_WRITE_TIMEOUT", 15 * time.Second, &cfg.WriteTimeout},
		{"HTTP_IDLE_TIMEOUT", 60 * time.Second, &cfg.IdleTimeout},
		{"SESSION_IDLE_TTL", 30 * time.Minute, &cfg.SessionIdleTTL},
	}
	for _, d := range durations {
		if *d.dst, err = durationEnv(d.key, d.fallback); err != nil {
			return Config{}, err
		}
	}
	if cfg.CookieSecure, err = boolEnv("COOKIE_SECURE", true); err != nil {
		return Config{}, err
	}
	if cfg.TrustProxyHeaders, err = boolEnv("TRUST_PROXY_HEADERS", false); err != nil {
		return Config{}, err
	}
	if cfg.RateLimitPerMin, err = intEnv("RATE_LIMIT_PER_MINUTE", 120); err != nil {
		return Config{}, err
	}
	if cfg.AuthRateLimitMin, err = intEnv("AUTH_RATE_LIMIT_PER_MINUTE", 20); err != nil {
		return Config{}, err
	}
	return cfg, cfg.validate()
}

func (c Config) validate() error {
	var errs []error
	if c.OIDC.ClientSecret == "" {
		errs = append(errs, errors.New("config: OIDC_CLIENT_SECRET is required"))
	}
	if len(c.SessionSecret) < 32 {
		errs = append(errs, errors.New("config: SESSION_SECRET must be at least 32 characters"))
	}
	for key, raw := range map[string]string{
		"OIDC_PUBLIC_BASE":   c.OIDC.PublicBase,
		"OIDC_INTERNAL_BASE": c.OIDC.InternalBase,
		"APP_BASE_URL":       c.AppBaseURL,
		"UPSTREAM_CUSTOMER":  c.Upstreams.Customer,
		"UPSTREAM_LEDGER":    c.Upstreams.Ledger,
	} {
		u, err := url.Parse(raw)
		if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
			errs = append(errs, fmt.Errorf("config: %s=%q is not an absolute http(s) URL", key, raw))
		}
	}
	return errors.Join(errs...)
}

func getEnv(key, fallback string) string {
	if v, ok := os.LookupEnv(key); ok && v != "" {
		return v
	}
	return fallback
}

func boolEnv(key string, fallback bool) (bool, error) {
	raw, ok := os.LookupEnv(key)
	if !ok || raw == "" {
		return fallback, nil
	}
	v, err := strconv.ParseBool(raw)
	if err != nil {
		return false, fmt.Errorf("config: %s=%q is not a boolean", key, raw)
	}
	return v, nil
}

func intEnv(key string, fallback int) (int, error) {
	raw, ok := os.LookupEnv(key)
	if !ok || raw == "" {
		return fallback, nil
	}
	v, err := strconv.Atoi(raw)
	if err != nil || v <= 0 {
		return 0, fmt.Errorf("config: %s=%q must be a positive integer", key, raw)
	}
	return v, nil
}

func durationEnv(key string, fallback time.Duration) (time.Duration, error) {
	raw, ok := os.LookupEnv(key)
	if !ok || raw == "" {
		return fallback, nil
	}
	if secs, err := strconv.Atoi(raw); err == nil {
		if secs <= 0 {
			return 0, fmt.Errorf("config: %s must be positive", key)
		}
		return time.Duration(secs) * time.Second, nil
	}
	d, err := time.ParseDuration(raw)
	if err != nil {
		return 0, fmt.Errorf("config: %s=%q is not a duration: %w", key, raw, err)
	}
	if d <= 0 {
		return 0, fmt.Errorf("config: %s must be positive", key)
	}
	return d, nil
}
