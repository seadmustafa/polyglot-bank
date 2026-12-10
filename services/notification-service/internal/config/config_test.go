package config

import (
	"testing"
	"time"
)

func TestLoadDefaults(t *testing.T) {
	cfg, err := Load()
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.ListenAddr != ":8086" || cfg.ShutdownTimeout != 15*time.Second {
		t.Fatalf("unexpected defaults: %+v", cfg)
	}
}

func TestLoadAcceptsSecondsAndDurations(t *testing.T) {
	t.Setenv("SHUTDOWN_TIMEOUT", "5")
	t.Setenv("HTTP_READ_TIMEOUT", "750ms")

	cfg, err := Load()
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.ShutdownTimeout != 5*time.Second || cfg.ReadTimeout != 750*time.Millisecond {
		t.Fatalf("parsed = %+v", cfg)
	}
}

func TestLoadRejectsBadDuration(t *testing.T) {
	t.Setenv("HTTP_IDLE_TIMEOUT", "soon")
	if _, err := Load(); err == nil {
		t.Fatal("expected an error for a malformed duration")
	}
}
