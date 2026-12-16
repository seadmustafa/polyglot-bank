package config

import (
	"strings"
	"testing"
	"time"
)

func withRequired(t *testing.T) {
	t.Helper()
	t.Setenv("OIDC_CLIENT_SECRET", "client-secret")
	t.Setenv("SESSION_SECRET", strings.Repeat("s", 32))
}

func TestLoadDefaults(t *testing.T) {
	withRequired(t)
	cfg, err := Load()
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.HTTP.ListenAddr != ":8080" || cfg.HTTP.ShutdownTimeout != 15*time.Second || cfg.SessionIdleTTL != 30*time.Minute {
		t.Fatalf("unexpected defaults: %+v", cfg)
	}
	if cfg.OIDC.InternalBase != cfg.OIDC.PublicBase {
		t.Fatalf("internal base should default to public base")
	}
}

func TestOIDCEndpointsSplitPublicAndInternal(t *testing.T) {
	withRequired(t)
	t.Setenv("OIDC_PUBLIC_BASE", "http://localhost:8180/realms/pb/")
	t.Setenv("OIDC_INTERNAL_BASE", "http://keycloak:8080/realms/pb")

	cfg, err := Load()
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	o := cfg.OIDC
	if o.Issuer() != "http://localhost:8180/realms/pb" {
		t.Errorf("issuer = %q", o.Issuer())
	}
	if !strings.HasPrefix(o.AuthURL(), "http://localhost:8180/") || !strings.HasPrefix(o.EndSessionURL(), "http://localhost:8180/") {
		t.Errorf("browser endpoints must use the public base")
	}
	if !strings.HasPrefix(o.TokenURL(), "http://keycloak:8080/") || !strings.HasPrefix(o.JWKSURL(), "http://keycloak:8080/") {
		t.Errorf("back-channel endpoints must use the internal base")
	}
}

func TestLoadAcceptsSecondsAndDurations(t *testing.T) {
	withRequired(t)
	t.Setenv("SHUTDOWN_TIMEOUT", "5")
	t.Setenv("HTTP_READ_TIMEOUT", "750ms")

	cfg, err := Load()
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.HTTP.ShutdownTimeout != 5*time.Second || cfg.HTTP.ReadTimeout != 750*time.Millisecond {
		t.Fatalf("parsed = %+v", cfg)
	}
}

func TestLoadRejectsBadValues(t *testing.T) {
	cases := map[string]string{
		"HTTP_IDLE_TIMEOUT":     "soon",
		"TRUST_PROXY_HEADERS":   "maybe",
		"RATE_LIMIT_PER_MINUTE": "-1",
		"UPSTREAM_LEDGER":       "ledger:8083",
		"UPSTREAM_INSIGHTS":     "insights:8085",
		"SESSION_IDLE_TTL":      "0",
	}
	for key, value := range cases {
		t.Run(key, func(t *testing.T) {
			withRequired(t)
			t.Setenv(key, value)
			if _, err := Load(); err == nil {
				t.Fatalf("expected an error for %s=%q", key, value)
			}
		})
	}
}

func TestLoadRequiresSecrets(t *testing.T) {
	t.Setenv("OIDC_CLIENT_SECRET", "")
	t.Setenv("SESSION_SECRET", "too-short")
	_, err := Load()
	if err == nil {
		t.Fatal("expected an error")
	}
	for _, want := range []string{"OIDC_CLIENT_SECRET", "SESSION_SECRET"} {
		if !strings.Contains(err.Error(), want) {
			t.Errorf("error %q does not mention %s", err, want)
		}
	}
}
