package push

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"time"
)

// StreamOptions tune one server-sent events stream.
type StreamOptions struct {
	// Heartbeat is how often a comment line is sent so proxies keep an idle stream open.
	Heartbeat time.Duration
	// Lifetime ends the stream; the browser reconnects through the gateway, which refreshes the
	// session's access token, so no stream outlives the token it was opened with by much.
	Lifetime time.Duration
	// WriteTimeout bounds each write, so a client that stops reading frees its stream.
	WriteTimeout time.Duration
	// RetryAfter is the reconnect delay the browser is told to use.
	RetryAfter time.Duration
}

// DefaultStreamOptions suit the gateway's 5-minute access tokens and proxies with 60-second idle
// timeouts.
var DefaultStreamOptions = StreamOptions{
	Heartbeat:    15 * time.Second,
	Lifetime:     4 * time.Minute,
	WriteTimeout: 10 * time.Second,
	RetryAfter:   3 * time.Second,
}

// Event is one notification as the browser receives it; the same fields as GET /v1/notifications.
type Event struct {
	NotificationID string    `json:"notificationId"`
	Kind           string    `json:"kind"`
	Title          string    `json:"title"`
	Body           string    `json:"body"`
	TransferID     string    `json:"transferId,omitempty"`
	CreatedAt      time.Time `json:"createdAt"`
}

// Serve writes sub's messages to w as server-sent events until the client goes away, the
// lifetime ends, or a write fails. Event types:
//
//	ready         the stream is open; reload the list once, as anything before it is not pushed
//	notification  a new notification (data: Event)
//	resync        messages may have been missed; reload the list
func Serve(ctx context.Context, w http.ResponseWriter, sub *Subscription, opts StreamOptions, now func() time.Time) error {
	rc := http.NewResponseController(w)
	h := w.Header()
	h.Set("Content-Type", "text/event-stream")
	h.Set("Cache-Control", "no-store")
	// Tells nginx (the web app's server and the ingress) not to buffer the stream.
	h.Set("X-Accel-Buffering", "no")
	w.WriteHeader(http.StatusOK)

	write := func(frame string) error {
		// Per-write deadline: replaces the server's WriteTimeout, which would end every stream.
		if err := rc.SetWriteDeadline(now().Add(opts.WriteTimeout)); err != nil {
			return fmt.Errorf("stream needs per-write deadlines: %w", err)
		}
		// The body is text/event-stream with nosniff set, never HTML: every frame is either a
		// fixed string or JSON from encoding/json, whose output contains no raw newline.
		// nosemgrep: go.lang.security.audit.xss.no-io-writestring-to-responsewriter.no-io-writestring-to-responsewriter
		if _, err := io.WriteString(w, frame); err != nil {
			return err
		}
		return rc.Flush()
	}

	if err := write(fmt.Sprintf("retry: %d\nevent: ready\ndata: {}\n\n", opts.RetryAfter.Milliseconds())); err != nil {
		return err
	}
	heartbeat := time.NewTicker(opts.Heartbeat)
	defer heartbeat.Stop()
	lifetime := time.NewTimer(opts.Lifetime)
	defer lifetime.Stop()
	for {
		select {
		case <-ctx.Done():
			return nil
		case <-lifetime.C:
			return nil
		case <-heartbeat.C:
			if err := write(": keep-alive\n\n"); err != nil {
				return err
			}
		case m := <-sub.C:
			frame, err := encode(m)
			if err != nil {
				return err
			}
			if err := write(frame); err != nil {
				return err
			}
		}
	}
}

func encode(m Message) (string, error) {
	if m.Resync {
		return "event: resync\ndata: {}\n\n", nil
	}
	n := m.Notification
	data, err := json.Marshal(Event{n.ID, n.Kind, n.Title, n.Body, n.TransferID, n.CreatedAt.UTC()})
	if err != nil {
		return "", err
	}
	// JSON never contains a raw newline, so the data field is one line.
	return fmt.Sprintf("id: %s\nevent: notification\ndata: %s\n\n", n.ID, data), nil
}
