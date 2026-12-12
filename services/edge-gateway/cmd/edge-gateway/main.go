// Command edge-gateway is Polyglot Bank's single public entry point (API gateway and BFF).
package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"os"
	"os/signal"
	"syscall"

	"github.com/redis/go-redis/v9"

	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/auth"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/config"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/oidc"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/proxy"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/ratelimit"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/server"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/session"
)

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, &slog.HandlerOptions{Level: slog.LevelInfo}))

	if err := run(logger); err != nil {
		logger.Error("edge-gateway stopped with error", slog.String("error", err.Error()))
		os.Exit(1)
	}
}

func run(logger *slog.Logger) error {
	cfg, err := config.Load()
	if err != nil {
		return err
	}
	logger = logger.With(slog.String("service", cfg.ServiceName), slog.String("version", cfg.Version))

	valkey := redis.NewClient(&redis.Options{Addr: cfg.ValkeyAddr, Password: cfg.ValkeyPassword})
	defer valkey.Close()

	store, err := session.NewStore(session.NewValkeyKV(valkey), cfg.SessionSecret)
	if err != nil {
		return err
	}
	limiter := ratelimit.NewValkey(valkey)

	provider := oidc.New(oidc.Config{
		Endpoints: oidc.Endpoints{
			Issuer: cfg.OIDC.Issuer(), AuthURL: cfg.OIDC.AuthURL(), TokenURL: cfg.OIDC.TokenURL(),
			JWKSURL: cfg.OIDC.JWKSURL(), EndSession: cfg.OIDC.EndSessionURL(),
		},
		ClientID: cfg.OIDC.ClientID, ClientSecret: cfg.OIDC.ClientSecret,
		RedirectURL: cfg.AppBaseURL + "/auth/callback", APIAudience: cfg.OIDC.APIAudience,
	}, nil)

	authHandlers := auth.New(store, provider, limiter, auth.Options{
		AppBaseURL: cfg.AppBaseURL, CookieSecure: cfg.CookieSecure, IdleTTL: cfg.SessionIdleTTL,
		TrustProxyHeaders: cfg.TrustProxyHeaders, AuthLimitPerMin: cfg.AuthRateLimitMin,
		SessionLimitPerMin: cfg.RateLimitPerMin,
	}, logger)

	routes, err := upstreamRoutes(cfg.Upstreams)
	if err != nil {
		return err
	}
	api := proxy.New(proxy.Options{Routes: routes, LimitPerMin: cfg.RateLimitPerMin, TrustProxyHeaders: cfg.TrustProxyHeaders}, limiter, logger)

	srv := server.New(server.Info{Service: cfg.ServiceName, Version: cfg.Version}, logger, server.Options{
		Routes: func(mux *http.ServeMux) {
			authHandlers.Register(mux)
			mux.Handle("/v1/", authHandlers.RequireSession(api.Handler()))
		},
		Ready: store.Ping,
	})

	httpServer := &http.Server{
		Addr:              cfg.ListenAddr,
		Handler:           srv.Handler(),
		ReadHeaderTimeout: cfg.ReadTimeout,
		ReadTimeout:       cfg.ReadTimeout,
		WriteTimeout:      cfg.WriteTimeout,
		IdleTimeout:       cfg.IdleTimeout,
		MaxHeaderBytes:    1 << 16,
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	errCh := make(chan error, 1)
	go func() {
		logger.Info("listening", slog.String("addr", cfg.ListenAddr))
		if err := httpServer.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			errCh <- err
		}
		close(errCh)
	}()
	srv.SetReady(true)

	select {
	case err := <-errCh:
		return err
	case <-ctx.Done():
	}

	// Stop taking new traffic first, then drain in-flight requests.
	srv.SetReady(false)
	logger.Info("shutting down")
	shutdownCtx, cancel := context.WithTimeout(context.Background(), cfg.ShutdownTimeout)
	defer cancel()
	return httpServer.Shutdown(shutdownCtx)
}

func upstreamRoutes(u config.Upstreams) ([]proxy.Route, error) {
	customer, err := url.Parse(u.Customer)
	if err != nil {
		return nil, fmt.Errorf("upstream customer: %w", err)
	}
	ledger, err := url.Parse(u.Ledger)
	if err != nil {
		return nil, fmt.Errorf("upstream ledger: %w", err)
	}
	return []proxy.Route{
		{Prefix: "/v1/me", Upstream: customer},
		{Prefix: "/v1/accounts", Upstream: ledger},
	}, nil
}
