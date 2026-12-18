// Command edge-gateway is Polyglot Bank's single public entry point (API gateway and BFF).
package main

import (
	"context"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"os"
	"time"

	"github.com/redis/go-redis/extra/redisotel/v9"
	"github.com/redis/go-redis/v9"
	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"

	"github.com/seadmustafa/polyglot-bank/libs/go-platform/httpserver"
	"github.com/seadmustafa/polyglot-bank/libs/go-platform/telemetry"

	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/auth"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/config"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/oidc"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/proxy"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/ratelimit"
	"github.com/seadmustafa/polyglot-bank/services/edge-gateway/internal/session"
)

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, &slog.HandlerOptions{Level: slog.LevelInfo}))

	if err := run(logger); err != nil {
		logger.Error("edge-gateway stopped with error", slog.String("error", err.Error()))
		os.Exit(1)
	}
}

func run(logger *slog.Logger) (err error) {
	cfg, err := config.Load()
	if err != nil {
		return err
	}
	logger = logger.With(slog.String("service", cfg.Service.Name), slog.String("version", cfg.Service.Version))

	shutdownTelemetry, err := telemetry.Setup(context.Background(), telemetry.Service{Name: cfg.Service.Name, Version: cfg.Service.Version})
	if err != nil {
		return err
	}
	defer func() {
		ctx, cancel := context.WithTimeout(context.Background(), cfg.HTTP.ShutdownTimeout)
		defer cancel()
		if flushErr := shutdownTelemetry(ctx); flushErr != nil {
			logger.Warn("telemetry flush failed", slog.String("error", flushErr.Error()))
		}
	}()

	valkey := redis.NewClient(&redis.Options{Addr: cfg.ValkeyAddr, Password: cfg.ValkeyPassword})
	defer func() { _ = valkey.Close() }()
	// Session and rate-limit calls appear as child spans; commands are recorded without values.
	if err := redisotel.InstrumentTracing(valkey, redisotel.WithDBStatement(false)); err != nil {
		return err
	}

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
	}, &http.Client{Timeout: 5 * time.Second, Transport: otelhttp.NewTransport(http.DefaultTransport)})

	authHandlers := auth.New(store, provider, limiter, auth.Options{
		AppBaseURL: cfg.AppBaseURL, IdleTTL: cfg.SessionIdleTTL,
		TrustProxyHeaders: cfg.TrustProxyHeaders, AuthLimitPerMin: cfg.AuthRateLimitMin,
		SessionLimitPerMin: cfg.RateLimitPerMin,
	}, logger)

	routes, err := upstreamRoutes(cfg.Upstreams)
	if err != nil {
		return err
	}
	api := proxy.New(proxy.Options{
		Routes: routes, LimitPerMin: cfg.RateLimitPerMin, TrustProxyHeaders: cfg.TrustProxyHeaders,
		Streams: []string{"/v1/notifications/stream"},
	}, limiter, logger)

	guarded := authHandlers.RequireSession(api.Handler())
	srv := httpserver.New(httpserver.Info{Service: cfg.Service.Name, Version: cfg.Service.Version}, logger, httpserver.Options{
		Routes: func(mux *http.ServeMux) {
			authHandlers.Register(mux)
			// One pattern per upstream route, so spans and the request-duration metric say which
			// API was called ("/v1/transfers/"), not just "/v1/".
			for _, rt := range routes {
				mux.Handle(rt.Prefix, guarded)
				mux.Handle(rt.Prefix+"/", guarded)
			}
			mux.Handle("/v1/", guarded)
		},
		Ready:          store.Ping,
		PublicEndpoint: true,
	})
	return httpserver.Run(context.Background(), logger, srv, cfg.HTTP)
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
	payment, err := url.Parse(u.Payment)
	if err != nil {
		return nil, fmt.Errorf("upstream payment: %w", err)
	}
	notification, err := url.Parse(u.Notification)
	if err != nil {
		return nil, fmt.Errorf("upstream notification: %w", err)
	}
	insights, err := url.Parse(u.Insights)
	if err != nil {
		return nil, fmt.Errorf("upstream insights: %w", err)
	}
	return []proxy.Route{
		{Prefix: "/v1/me", Upstream: customer},
		{Prefix: "/v1/accounts", Upstream: ledger},
		{Prefix: "/v1/transfers", Upstream: payment},
		{Prefix: "/v1/fraud/reviews", Upstream: payment},
		{Prefix: "/v1/notifications", Upstream: notification},
		// The read side (CQRS): history and statements come from insights-service.
		{Prefix: "/v1/transactions", Upstream: insights},
		{Prefix: "/v1/statements", Upstream: insights},
	}, nil
}
