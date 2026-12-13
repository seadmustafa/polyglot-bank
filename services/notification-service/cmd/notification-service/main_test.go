package main

import (
	"io"
	"log/slog"
	"testing"
)

func TestRunRejectsInvalidConfiguration(t *testing.T) {
	t.Setenv("HTTP_IDLE_TIMEOUT", "soon")
	if err := run(slog.New(slog.NewJSONHandler(io.Discard, nil))); err == nil {
		t.Fatal("expected a configuration error")
	}
}
