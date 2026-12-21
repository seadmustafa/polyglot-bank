// Command notification-service turns customer and transfer events into in-app notifications
// and e-mails.
//
//	notification-service                    serve: HTTP API, Kafka consumers, e-mail dispatcher
//	notification-service replay-dlq TOPIC   send TOPIC.dlq back to TOPIC, then exit
package main

import (
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/twmb/franz-go/pkg/kgo"
	"go.opentelemetry.io/contrib/instrumentation/net/http/otelhttp"

	"github.com/seadmustafa/polyglot-bank/libs/go-platform/envconfig"
	"github.com/seadmustafa/polyglot-bank/libs/go-platform/httpserver"
	"github.com/seadmustafa/polyglot-bank/libs/go-platform/telemetry"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/api"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/broker"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/contacts"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/kafkaconf"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/mailer"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/notify"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/push"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/servicetoken"
	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/store"
)

// Topics this service reads.
var topics = []string{"customer.events", "payment.events"}

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, &slog.HandlerOptions{Level: slog.LevelInfo}))
	var err error
	if len(os.Args) == 3 && os.Args[1] == "replay-dlq" {
		err = replay(logger, os.Args[2])
	} else {
		err = run(logger)
	}
	if err != nil {
		logger.Error("notification-service stopped with error", slog.String("error", err.Error()))
		os.Exit(1)
	}
}

type config struct {
	http          envconfig.HTTP
	databaseURL   string
	kafka         string
	smtpAddr      string
	mailFrom      string
	customerURL   string
	tokenURL      string
	clientID      string
	clientSecret  string
	mailInterval  time.Duration
	consumerGroup string
	// streamsPerCustomer caps a customer's open push streams on one replica.
	streamsPerCustomer int
	kafkaOpts          []kgo.Opt
}

func load() (config, error) {
	httpCfg, err := envconfig.LoadHTTP(":8086")
	if err != nil {
		return config{}, err
	}
	interval, err := envconfig.Duration("MAIL_INTERVAL", 2*time.Second)
	if err != nil {
		return config{}, err
	}
	streams, err := envconfig.Int("STREAMS_PER_CUSTOMER", 5)
	if err != nil {
		return config{}, err
	}
	c := config{
		http:          httpCfg,
		databaseURL:   envconfig.String("DATABASE_URL", ""),
		kafka:         envconfig.String("KAFKA_BOOTSTRAP", "kafka:9092"),
		smtpAddr:      envconfig.String("SMTP_ADDR", "mailpit:1025"),
		mailFrom:      envconfig.String("MAIL_FROM", "no-reply@polyglot-bank.local"),
		customerURL:   envconfig.String("CUSTOMER_SERVICE_URL", "http://customer-service:8081"),
		tokenURL:      envconfig.String("OIDC_INTERNAL_BASE", "http://keycloak:8080/realms/polyglot-bank") + "/protocol/openid-connect/token",
		clientID:      envconfig.String("SERVICE_CLIENT_ID", "pb-notification"),
		clientSecret:  envconfig.String("PB_NOTIFICATION_CLIENT_SECRET", ""),
		mailInterval:  interval,
		consumerGroup: envconfig.String("CONSUMER_GROUP", "notification-service"),

		streamsPerCustomer: streams,
	}
	if c.databaseURL == "" {
		return config{}, errors.New("DATABASE_URL is required")
	}
	if c.kafkaOpts, err = kafkaconf.FromEnv().Options(); err != nil {
		return config{}, err
	}
	return c, nil
}

func run(logger *slog.Logger) error {
	cfg, err := load()
	if err != nil {
		return err
	}
	svc := envconfig.LoadService("notification-service")
	logger = logger.With(slog.String("service", svc.Name), slog.String("version", svc.Version))
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	shutdownTelemetry, err := telemetry.Setup(ctx, telemetry.Service{Name: svc.Name, Version: svc.Version})
	if err != nil {
		return err
	}
	defer func() {
		flushCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), cfg.http.ShutdownTimeout)
		defer cancel()
		if flushErr := shutdownTelemetry(flushCtx); flushErr != nil {
			logger.Warn("telemetry flush failed", slog.String("error", flushErr.Error()))
		}
	}()

	db, err := store.Open(ctx, cfg.databaseURL)
	if err != nil {
		return fmt.Errorf("database: %w", err)
	}
	defer func() { _ = db.Close() }()
	if err := db.Migrate(ctx); err != nil {
		return fmt.Errorf("migrations: %w", err)
	}

	// Calls to customer-service and Keycloak are client spans that carry the trace onward.
	client := &http.Client{Timeout: 5 * time.Second, Transport: otelhttp.NewTransport(http.DefaultTransport)}
	handler := notify.NewHandler(db, time.Now, newID)
	go consume(ctx, logger, cfg, handler, cfg.consumerGroup, topics)
	retryTopics := []string{topics[0] + ".retry", topics[1] + ".retry"}
	go consume(ctx, logger, cfg, handler, cfg.consumerGroup+"-retry", retryTopics)

	tokens := &servicetoken.Source{TokenURL: cfg.tokenURL, ClientID: cfg.clientID, ClientSecret: cfg.clientSecret, HTTP: client, Now: time.Now}
	dispatcher := &mailer.Dispatcher{
		Queue: db, Sender: mailer.SMTPSender{Addr: cfg.smtpAddr, From: cfg.mailFrom},
		Contacts: &contacts.Directory{BaseURL: cfg.customerURL, Tokens: tokens, HTTP: client},
		Now:      time.Now, Logger: logger, BatchSize: 20,
	}
	go dispatcher.Run(ctx, cfg.mailInterval)

	// New notifications reach the browsers listening on any replica through PostgreSQL
	// LISTEN/NOTIFY (package push).
	listener, err := push.NewPQListener(cfg.databaseURL, logger)
	if err != nil {
		return fmt.Errorf("notification listener: %w", err)
	}
	defer func() { _ = listener.Close() }()
	hub := push.NewHub(cfg.streamsPerCustomer, 32)
	go push.Listen(ctx, listener.Notify, hub, db, logger)

	routes := &api.Handler{
		Customers: &api.CustomerService{BaseURL: cfg.customerURL, HTTP: client}, Store: db,
		Hub: hub, Stream: push.DefaultStreamOptions, Logger: logger,
	}
	srv := httpserver.New(httpserver.Info{Service: svc.Name, Version: svc.Version}, logger,
		httpserver.Options{Routes: routes.Routes, Ready: db.Ping})
	return httpserver.Run(ctx, logger, srv, cfg.http)
}

// consume runs a consumer group and restarts it after a failure, until ctx ends.
func consume(ctx context.Context, logger *slog.Logger, cfg config, h broker.Handler, group string, topics []string) {
	for ctx.Err() == nil {
		client, err := kgo.NewClient(append([]kgo.Opt{
			kgo.SeedBrokers(cfg.kafka),
			kgo.ConsumerGroup(group),
			kgo.ConsumeTopics(topics...),
			kgo.DisableAutoCommit(),
			kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()),
			kgo.MetadataMaxAge(30 * time.Second), // notice topics created after start-up
		}, cfg.kafkaOpts...)...)
		if err == nil {
			c := &broker.Consumer{Group: group, Client: client, Handler: h, Logger: logger.With("group", group), Now: time.Now,
				Backoff: broker.DefaultBackoff, Sleep: broker.SleepContext}
			err = c.Run(ctx)
			client.Close()
		}
		if err != nil {
			logger.Error("consumer stopped; restarting", "group", group, "error", err.Error())
		}
		_ = broker.SleepContext(ctx, 5*time.Second)
	}
}

func replay(logger *slog.Logger, topic string) error {
	kafka := envconfig.String("KAFKA_BOOTSTRAP", "kafka:9092")
	security, err := kafkaconf.FromEnv().Options()
	if err != nil {
		return err
	}
	client, err := kgo.NewClient(append([]kgo.Opt{
		kgo.SeedBrokers(kafka),
		kgo.ConsumerGroup("notification-dlq-replay"),
		kgo.ConsumeTopics(topic + ".dlq"),
		kgo.DisableAutoCommit(),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()),
	}, security...)...)
	if err != nil {
		return err
	}
	defer client.Close()
	n, err := broker.ReplayDLQ(context.Background(), client, topic, 10*time.Second)
	logger.Info("dead letters replayed", "topic", topic, "count", n)
	return err
}

// newID returns a random (version 4) UUID.
func newID() string {
	b := make([]byte, 16)
	if _, err := rand.Read(b); err != nil {
		panic(err) // crypto/rand does not fail on supported platforms
	}
	b[6] = b[6]&0x0f | 0x40
	b[8] = b[8]&0x3f | 0x80
	return fmt.Sprintf("%x-%x-%x-%x-%x", b[0:4], b[4:6], b[6:8], b[8:10], b[10:16])
}
