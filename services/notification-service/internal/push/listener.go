package push

import (
	"context"
	"log/slog"
	"strings"
	"time"

	"github.com/lib/pq"

	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/notify"
)

// Channel is the PostgreSQL notification channel; the payload is "<customer id>:<notification id>".
const Channel = "notifications"

// Payload is what a notification's transaction passes to pg_notify.
func Payload(customerID, notificationID string) string { return customerID + ":" + notificationID }

// Loader reads one notification by id.
type Loader interface {
	Get(ctx context.Context, id string) (notify.Notification, bool, error)
}

// Listen relays PostgreSQL notifications on Channel to the hub until ctx ends.
//
// A nil notification from the driver means the connection was lost and re-established: anything
// committed in between was not delivered, so every stream is told to resync.
func Listen(ctx context.Context, events <-chan *pq.Notification, hub *Hub, store Loader, log *slog.Logger) {
	for {
		select {
		case <-ctx.Done():
			return
		case n, ok := <-events:
			if !ok {
				return
			}
			if n == nil {
				log.WarnContext(ctx, "notification listener reconnected; streams resync")
				hub.ResyncAll()
				continue
			}
			relay(ctx, n.Extra, hub, store, log)
		}
	}
}

func relay(ctx context.Context, payload string, hub *Hub, store Loader, log *slog.Logger) {
	customerID, id, ok := strings.Cut(payload, ":")
	if !ok || customerID == "" || id == "" {
		log.WarnContext(ctx, "ignoring malformed notification payload")
		return
	}
	if !hub.Wants(customerID) {
		return
	}
	loadCtx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	n, found, err := store.Get(loadCtx, id)
	if err != nil || !found {
		// The row is committed (NOTIFY follows the commit), so this is an outage: resync the
		// customer's streams rather than drop the message silently.
		log.WarnContext(ctx, "could not load a pushed notification", slog.Bool("found", found), slog.Any("error", err))
		hub.Resync(customerID)
		return
	}
	hub.Publish(n)
}

// NewPQListener opens a listener on Channel. Close it when done.
func NewPQListener(dsn string, log *slog.Logger) (*pq.Listener, error) {
	l := pq.NewListener(dsn, time.Second, time.Minute, func(ev pq.ListenerEventType, err error) {
		if err != nil {
			log.Warn("notification listener connection", slog.Int("event", int(ev)), slog.String("error", err.Error()))
		}
	})
	if err := l.Listen(Channel); err != nil {
		_ = l.Close()
		return nil, err
	}
	return l, nil
}
