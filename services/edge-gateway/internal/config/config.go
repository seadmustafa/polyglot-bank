// Package config loads the edge gateway's runtime configuration from the environment.
package config

import (
	"errors"
	"fmt"
	"net/url"
	"os"
	"strings"
	"time"

	"github.com/seadmustafa/polyglot-bank/libs/go-platform/envconfig"
)

// Config holds every setting the gateway reads at start-up.
type Config struct {
	Service envconfig.Service
	HTTP    envconfig.HTTP

	OIDC OIDC

	// AppBaseURL is the browser-facing origin of the web app; the gateway is reached through it.
	AppBaseURL string

	ValkeyAddr     string
	ValkeyPassword string

	// SessionSecret derives the keys that encrypt sessions at rest and hash session ids.
	SessionSecret  string
	SessionIdleTTL time.Duration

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
	Customer     string
	Ledger       string
	Payment      string
	Notification string
	Insights     string
}

// Load reads the configuration from environment variables and applies safe defaults.
func Load() (Config, error) {
	cfg := Config{
		Service: envconfig.LoadService("edge-gateway"),
		OIDC: OIDC{
			PublicBase:   strings.TrimRight(envconfig.String("OIDC_PUBLIC_BASE", "http://localhost:8180/realms/polyglot-bank"), "/"),
			ClientID:     envconfig.String("OIDC_CLIENT_ID", "pb-gateway"),
			ClientSecret: os.Getenv("OIDC_CLIENT_SECRET"),
			APIAudience:  envconfig.String("OIDC_API_AUDIENCE", "polyglot-bank-api"),
		},
		AppBaseURL:     strings.TrimRight(envconfig.String("APP_BASE_URL", "http://localhost:5173"), "/"),
		ValkeyAddr:     envconfig.String("VALKEY_ADDR", "localhost:6379"),
		ValkeyPassword: os.Getenv("VALKEY_PASSWORD"),
		SessionSecret:  os.Getenv("SESSION_SECRET"),
		Upstreams: Upstreams{
			Customer:     strings.TrimRight(envconfig.String("UPSTREAM_CUSTOMER", "http://localhost:8081"), "/"),
			Ledger:       strings.TrimRight(envconfig.String("UPSTREAM_LEDGER", "http://localhost:8083"), "/"),
			Payment:      strings.TrimRight(envconfig.String("UPSTREAM_PAYMENT", "http://localhost:8082"), "/"),
			Notification: strings.TrimRight(envconfig.String("UPSTREAM_NOTIFICATION", "http://localhost:8086"), "/"),
			Insights:     strings.TrimRight(envconfig.String("UPSTREAM_INSIGHTS", "http://localhost:8085"), "/"),
		},
	}
	cfg.OIDC.InternalBase = strings.TrimRight(envconfig.String("OIDC_INTERNAL_BASE", cfg.OIDC.PublicBase), "/")

	var err error
	if cfg.HTTP, err = envconfig.LoadHTTP(":8080"); err != nil {
		return Config{}, err
	}
	if cfg.SessionIdleTTL, err = envconfig.Duration("SESSION_IDLE_TTL", 30*time.Minute); err != nil {
		return Config{}, err
	}
	if cfg.TrustProxyHeaders, err = envconfig.Bool("TRUST_PROXY_HEADERS", false); err != nil {
		return Config{}, err
	}
	if cfg.RateLimitPerMin, err = envconfig.Int("RATE_LIMIT_PER_MINUTE", 120); err != nil {
		return Config{}, err
	}
	if cfg.AuthRateLimitMin, err = envconfig.Int("AUTH_RATE_LIMIT_PER_MINUTE", 20); err != nil {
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
		"OIDC_PUBLIC_BASE":      c.OIDC.PublicBase,
		"OIDC_INTERNAL_BASE":    c.OIDC.InternalBase,
		"APP_BASE_URL":          c.AppBaseURL,
		"UPSTREAM_CUSTOMER":     c.Upstreams.Customer,
		"UPSTREAM_LEDGER":       c.Upstreams.Ledger,
		"UPSTREAM_PAYMENT":      c.Upstreams.Payment,
		"UPSTREAM_NOTIFICATION": c.Upstreams.Notification,
		"UPSTREAM_INSIGHTS":     c.Upstreams.Insights,
	} {
		u, err := url.Parse(raw)
		if err != nil || (u.Scheme != "http" && u.Scheme != "https") || u.Host == "" {
			errs = append(errs, fmt.Errorf("config: %s=%q is not an absolute http(s) URL", key, raw))
		}
	}
	return errors.Join(errs...)
}
