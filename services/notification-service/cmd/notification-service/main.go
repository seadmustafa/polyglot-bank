// Command notification-service delivers transfer and account alerts (server-sent events, email,
// SMS, push). Phase 3 adds the Kafka consumers and delivery channels.
package main

import (
	"context"
	"log/slog"
	"os"

	"github.com/seadmustafa/polyglot-bank/libs/go-platform/envconfig"
	"github.com/seadmustafa/polyglot-bank/libs/go-platform/httpserver"
)

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, &slog.HandlerOptions{Level: slog.LevelInfo}))
	if err := run(logger); err != nil {
		logger.Error("notification-service stopped with error", slog.String("error", err.Error()))
		os.Exit(1)
	}
}

func run(logger *slog.Logger) error {
	svc := envconfig.LoadService("notification-service")
	httpCfg, err := envconfig.LoadHTTP(":8086")
	if err != nil {
		return err
	}
	logger = logger.With(slog.String("service", svc.Name), slog.String("version", svc.Version))
	srv := httpserver.New(httpserver.Info{Service: svc.Name, Version: svc.Version}, logger, httpserver.Options{})
	return httpserver.Run(context.Background(), logger, srv, httpCfg)
}
