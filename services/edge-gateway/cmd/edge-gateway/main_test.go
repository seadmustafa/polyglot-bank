package main

import (
	"io"
	"log/slog"
	"testing"

	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/config"
)

func TestRunRejectsMissingSecrets(t *testing.T) {
	t.Setenv("OIDC_CLIENT_SECRET", "")
	if err := run(slog.New(slog.NewJSONHandler(io.Discard, nil))); err == nil {
		t.Fatal("expected a configuration error")
	}
}

func TestUpstreamRoutes(t *testing.T) {
	routes, err := upstreamRoutes(config.Upstreams{
		Customer: "http://customer:8081",
		Ledger:   "http://ledger:8083",
		Payment:  "http://payment:8082",
	})
	if err != nil || len(routes) != 4 || routes[0].Prefix != "/v1/me" || routes[1].Upstream.Host != "ledger:8083" || routes[2].Upstream.Host != "payment:8082" || routes[3].Prefix != "/v1/fraud/reviews" {
		t.Fatalf("routes = %+v, %v", routes, err)
	}
}
