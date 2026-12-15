package main

import (
	"io"
	"log/slog"
	"regexp"
	"testing"
)

func TestRunRejectsInvalidConfiguration(t *testing.T) {
	t.Setenv("HTTP_IDLE_TIMEOUT", "soon")
	if err := run(slog.New(slog.NewJSONHandler(io.Discard, nil))); err == nil {
		t.Fatal("expected a configuration error")
	}
}

func TestDatabaseURLIsRequired(t *testing.T) {
	t.Setenv("DATABASE_URL", "")
	if _, err := load(); err == nil {
		t.Fatal("expected an error without DATABASE_URL")
	}
	t.Setenv("DATABASE_URL", "postgres://x")
	t.Setenv("MAIL_INTERVAL", "often")
	if _, err := load(); err == nil {
		t.Fatal("expected an error for MAIL_INTERVAL")
	}
}

func TestNewIDIsAVersion4UUID(t *testing.T) {
	v4 := regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$`)
	for i := 0; i < 100; i++ {
		if id := newID(); !v4.MatchString(id) {
			t.Fatalf("not a v4 uuid: %s", id)
		}
	}
}
