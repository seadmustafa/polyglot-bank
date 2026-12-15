// Package broker connects the notification handler to Kafka with retry and dead-letter topics.
//
// A failed event is not retried in place, which would block its partition. It is copied to
// "<topic>.retry" with an attempt counter and a not-before time, and the main consumer moves on.
// A second consumer group works through the retry topics after the back-off. After MaxAttempts,
// or at once for a permanent failure such as a malformed payload, the event goes to
// "<topic>.dlq". ReplayDLQ sends dead letters back to their topic once the cause is fixed;
// the handler's inbox makes replays safe.
package broker

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"strconv"
	"strings"
	"time"

	"github.com/twmb/franz-go/pkg/kgo"

	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/events"
)

// MaxAttempts counts the first try: an event is tried this often before it is dead-lettered.
const MaxAttempts = 4

// Handler applies one event.
type Handler interface {
	Handle(ctx context.Context, m events.Message) error
}

// Client is the part of *kgo.Client the consumers use.
type Client interface {
	PollFetches(ctx context.Context) kgo.Fetches
	ProduceSync(ctx context.Context, rs ...*kgo.Record) kgo.ProduceResults
	CommitUncommittedOffsets(ctx context.Context) error
}

// Consumer applies records from one consumer group.
type Consumer struct {
	Client  Client
	Handler Handler
	Logger  *slog.Logger
	Now     func() time.Time
	// Backoff is the wait before the given retry attempt (2 = first retry).
	Backoff func(attempt int) time.Duration
	// Sleep waits until the not-before time of a retry; tests replace it.
	Sleep func(ctx context.Context, d time.Duration) error
}

// DefaultBackoff waits 2 s, 10 s and 50 s before the three retries.
func DefaultBackoff(attempt int) time.Duration {
	d := 2 * time.Second
	for i := 2; i < attempt; i++ {
		d *= 5
	}
	return d
}

// SleepContext waits for d or until ctx ends.
func SleepContext(ctx context.Context, d time.Duration) error {
	if d <= 0 {
		return nil
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-t.C:
		return nil
	}
}

// Run polls until ctx ends. Offsets are committed only after every record of a poll has been
// applied or handed to a retry or dead-letter topic, so nothing is lost on a crash.
func (c *Consumer) Run(ctx context.Context) error {
	for {
		fetches := c.Client.PollFetches(ctx)
		if ctx.Err() != nil && fetches.NumRecords() == 0 {
			return nil
		}
		fetches.EachError(func(topic string, partition int32, err error) {
			c.Logger.Warn("fetch failed", "topic", topic, "partition", partition, "error", err.Error())
		})
		var firstErr error
		fetches.EachRecord(func(r *kgo.Record) {
			if firstErr == nil {
				firstErr = c.process(ctx, r)
			}
		})
		if firstErr != nil {
			if ctx.Err() != nil {
				return nil
			}
			return firstErr
		}
		// Commit even while shutting down: these records are done.
		commitCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
		err := c.Client.CommitUncommittedOffsets(commitCtx)
		cancel()
		if err != nil {
			c.Logger.Warn("offset commit failed; records may be redelivered", "error", err.Error())
		}
	}
}

func (c *Consumer) process(ctx context.Context, r *kgo.Record) error {
	m := toMessage(r)
	attempt := 1
	if raw := m.Headers[events.HeaderAttempt]; raw != "" {
		if n, err := strconv.Atoi(raw); err == nil {
			attempt = n
		}
	}
	if raw := m.Headers[events.HeaderNotBefore]; raw != "" {
		if notBefore, err := time.Parse(time.RFC3339Nano, raw); err == nil {
			if err := c.Sleep(ctx, notBefore.Sub(c.Now())); err != nil {
				return err
			}
		}
	}
	err := c.Handler.Handle(ctx, m)
	if err == nil {
		return nil
	}
	if ctx.Err() != nil {
		return ctx.Err()
	}
	source := m.SourceTopic()
	next := attempt + 1
	target := source + ".retry"
	if errors.Is(err, events.ErrPermanent) || next > MaxAttempts {
		target = source + ".dlq"
	}
	c.Logger.Warn("event failed", "topic", source, "eventId", m.EventID(), "eventType", m.EventType(),
		"attempt", attempt, "to", target, "error", err.Error())
	out := &kgo.Record{Topic: target, Key: r.Key, Value: r.Value, Headers: withRetryHeaders(r.Headers, map[string]string{
		events.HeaderAttempt:       strconv.Itoa(next),
		events.HeaderOriginalTopic: source,
		events.HeaderNotBefore:     c.Now().Add(c.Backoff(next)).UTC().Format(time.RFC3339Nano),
		events.HeaderError:         truncate(err.Error(), 500),
	})}
	return c.Client.ProduceSync(ctx, out).FirstErr()
}

// ReplayDLQ copies the records of "<topic>.dlq" back to topic with the retry headers removed,
// commits them and returns how many were replayed. It stops after idle without new records.
func ReplayDLQ(ctx context.Context, client Client, topic string, idle time.Duration) (int, error) {
	replayed := 0
	for {
		pollCtx, cancel := context.WithTimeout(ctx, idle)
		fetches := client.PollFetches(pollCtx)
		cancel()
		if ctx.Err() != nil {
			return replayed, ctx.Err()
		}
		var batch []*kgo.Record
		fetches.EachRecord(func(r *kgo.Record) {
			batch = append(batch, &kgo.Record{Topic: topic, Key: r.Key, Value: r.Value, Headers: withRetryHeaders(r.Headers, nil)})
		})
		if len(batch) == 0 {
			return replayed, nil
		}
		if err := client.ProduceSync(ctx, batch...).FirstErr(); err != nil {
			return replayed, fmt.Errorf("replay to %s: %w", topic, err)
		}
		if err := client.CommitUncommittedOffsets(ctx); err != nil {
			return replayed, err
		}
		replayed += len(batch)
	}
}

// withRetryHeaders drops existing retry headers and adds set.
func withRetryHeaders(headers []kgo.RecordHeader, set map[string]string) []kgo.RecordHeader {
	out := make([]kgo.RecordHeader, 0, len(headers)+len(set))
	for _, h := range headers {
		if !strings.HasPrefix(h.Key, "x-") {
			out = append(out, h)
		}
	}
	for _, k := range []string{events.HeaderAttempt, events.HeaderOriginalTopic, events.HeaderNotBefore, events.HeaderError} {
		if v, ok := set[k]; ok {
			out = append(out, kgo.RecordHeader{Key: k, Value: []byte(v)})
		}
	}
	return out
}

func toMessage(r *kgo.Record) events.Message {
	headers := make(map[string]string, len(r.Headers))
	for _, h := range r.Headers {
		headers[h.Key] = string(h.Value)
	}
	return events.Message{
		Topic: r.Topic, Partition: r.Partition, Offset: r.Offset,
		Key: strings.Trim(string(r.Key), `"`), Value: r.Value, Headers: headers,
	}
}

func truncate(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return s[:n]
}
