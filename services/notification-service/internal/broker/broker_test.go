package broker

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"sync"
	"testing"
	"time"

	"github.com/twmb/franz-go/pkg/kfake"
	"github.com/twmb/franz-go/pkg/kgo"

	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/events"
)

// recorder handles events with a programmable outcome and remembers what it saw.
type recorder struct {
	mu   sync.Mutex
	seen []events.Message
	fail func(m events.Message) error
}

func (r *recorder) Handle(_ context.Context, m events.Message) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.seen = append(r.seen, m)
	if r.fail != nil {
		return r.fail(m)
	}
	return nil
}

func (r *recorder) count() int {
	r.mu.Lock()
	defer r.mu.Unlock()
	return len(r.seen)
}

func cluster(t *testing.T) []string {
	t.Helper()
	c, err := kfake.NewCluster(kfake.NumBrokers(1), kfake.SeedTopics(1,
		"payment.events", "payment.events.retry", "payment.events.dlq"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(c.Close)
	return c.ListenAddrs()
}

func client(t *testing.T, addrs []string, group string, topics ...string) *kgo.Client {
	t.Helper()
	opts := []kgo.Opt{kgo.SeedBrokers(addrs...), kgo.FetchMaxWait(100 * time.Millisecond)}
	if group == "" && len(topics) > 0 {
		opts = append(opts, kgo.ConsumeTopics(topics...))
	}
	if group != "" {
		opts = append(opts, kgo.ConsumerGroup(group), kgo.ConsumeTopics(topics...), kgo.DisableAutoCommit(),
			kgo.ConsumeResetOffset(kgo.NewOffset().AtStart()))
	}
	cl, err := kgo.NewClient(opts...)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(cl.Close)
	return cl
}

func produce(t *testing.T, cl *kgo.Client, topic, id string) {
	t.Helper()
	rec := &kgo.Record{Topic: topic, Key: []byte("t-1"), Value: []byte(`{"state":"COMPLETED"}`), Headers: []kgo.RecordHeader{
		{Key: "id", Value: []byte(id)}, {Key: "eventType", Value: []byte("TransferStateChanged")},
	}}
	if err := cl.ProduceSync(context.Background(), rec).FirstErr(); err != nil {
		t.Fatal(err)
	}
}

func run(t *testing.T, cl *kgo.Client, h Handler) (stop func()) {
	t.Helper()
	ctx, cancel := context.WithCancel(context.Background())
	c := &Consumer{Client: cl, Handler: h, Logger: slog.New(slog.NewTextHandler(io.Discard, nil)), Now: time.Now,
		Backoff: func(int) time.Duration { return 0 }, Sleep: SleepContext}
	done := make(chan error, 1)
	go func() { done <- c.Run(ctx) }()
	return func() {
		cancel()
		if err := <-done; err != nil {
			t.Errorf("consumer: %v", err)
		}
		cl.Close() // leave the group now, not after the session timeout
	}
}

func eventually(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(15 * time.Second)
	for !cond() {
		if time.Now().After(deadline) {
			t.Fatalf("timed out waiting for %s", what)
		}
		time.Sleep(20 * time.Millisecond)
	}
}

// drain reads every record currently on topic.
func drain(t *testing.T, addrs []string, topic string) []*kgo.Record {
	t.Helper()
	cl := client(t, addrs, "", topic)
	var out []*kgo.Record
	for {
		ctx, cancel := context.WithTimeout(context.Background(), 500*time.Millisecond)
		f := cl.PollFetches(ctx)
		cancel()
		n := 0
		f.EachRecord(func(r *kgo.Record) { out = append(out, r); n++ })
		if n == 0 {
			return out
		}
	}
}

func header(r *kgo.Record, key string) string {
	for _, h := range r.Headers {
		if h.Key == key {
			return string(h.Value)
		}
	}
	return ""
}

func TestHandledEventsAreCommitted(t *testing.T) {
	addrs := cluster(t)
	producer := client(t, addrs, "")
	produce(t, producer, "payment.events", "e-1")
	h := &recorder{}
	stop := run(t, client(t, addrs, "g-ok", "payment.events"), h)
	eventually(t, "the event", func() bool { return h.count() == 1 })
	stop()

	// A new member of the same group starts after the committed offset.
	again := &recorder{}
	stop = run(t, client(t, addrs, "g-ok", "payment.events"), again)
	produce(t, producer, "payment.events", "e-2")
	eventually(t, "only the new event", func() bool { return again.count() >= 1 })
	stop()
	if again.count() != 1 || again.seen[0].EventID() != "e-2" {
		t.Fatalf("redelivered a committed event: %+v", again.seen)
	}
}

func TestFailuresGoThroughRetriesToTheDeadLetterTopic(t *testing.T) {
	addrs := cluster(t)
	produce(t, client(t, addrs, ""), "payment.events", "e-flaky")
	alwaysFails := &recorder{fail: func(events.Message) error { return errors.New("db down") }}

	stopMain := run(t, client(t, addrs, "g-main", "payment.events"), alwaysFails)
	stopRetry := run(t, client(t, addrs, "g-retry", "payment.events.retry"), alwaysFails)
	var dead []*kgo.Record
	eventually(t, "the dead letter", func() bool { dead = drain(t, addrs, "payment.events.dlq"); return len(dead) == 1 })
	stopRetry()
	stopMain()
	if alwaysFails.count() != MaxAttempts {
		t.Fatalf("tried %d times, want %d", alwaysFails.count(), MaxAttempts)
	}

	if len(dead) != 1 {
		t.Fatalf("want one dead letter, got %d", len(dead))
	}
	if header(dead[0], events.HeaderAttempt) != "5" || header(dead[0], events.HeaderOriginalTopic) != "payment.events" ||
		header(dead[0], events.HeaderError) != "db down" || header(dead[0], "id") != "e-flaky" {
		t.Fatalf("unexpected dead-letter headers: %+v", dead[0].Headers)
	}
	retries := drain(t, addrs, "payment.events.retry")
	if len(retries) != MaxAttempts-1 {
		t.Fatalf("want %d retries, got %d", MaxAttempts-1, len(retries))
	}
	for _, r := range alwaysFails.seen {
		if r.SourceTopic() != "payment.events" || r.EventID() != "e-flaky" {
			t.Fatalf("lost the event identity on retry: %+v", r)
		}
	}
}

func TestPermanentFailuresSkipTheRetriesAndCanBeReplayed(t *testing.T) {
	addrs := cluster(t)
	produce(t, client(t, addrs, ""), "payment.events", "e-poison")
	poison := &recorder{fail: func(events.Message) error { return events.Permanent(errors.New("bad json")) }}
	stop := run(t, client(t, addrs, "g-poison", "payment.events"), poison)
	eventually(t, "the dead letter", func() bool { return len(drain(t, addrs, "payment.events.dlq")) == 1 })
	stop()
	if n := len(drain(t, addrs, "payment.events.retry")); n != 0 {
		t.Fatalf("a permanent failure was retried %d times", n)
	}

	replayer := client(t, addrs, "g-replay", "payment.events.dlq")
	replayed, err := ReplayDLQ(context.Background(), replayer, "payment.events", 5*time.Second)
	replayer.Close()
	if err != nil || replayed != 1 {
		t.Fatalf("replayed %d: %v", replayed, err)
	}
	main := drain(t, addrs, "payment.events")
	last := main[len(main)-1]
	if header(last, "id") != "e-poison" || header(last, events.HeaderAttempt) != "" || header(last, events.HeaderError) != "" {
		t.Fatalf("replayed record keeps retry headers: %+v", last.Headers)
	}
	again, err := ReplayDLQ(context.Background(), client(t, addrs, "g-replay", "payment.events.dlq"), "payment.events", 3*time.Second)
	if err != nil || again != 0 {
		t.Fatalf("a dead letter was replayed twice: %d %v", again, err)
	}
}

func TestRetriesWaitForTheirTime(t *testing.T) {
	var waited time.Duration
	now := time.Unix(1000, 0)
	c := &Consumer{Now: func() time.Time { return now }, Handler: &recorder{}, Logger: slog.New(slog.NewTextHandler(io.Discard, nil)),
		Sleep: func(_ context.Context, d time.Duration) error { waited = d; return nil }, Backoff: DefaultBackoff}
	r := &kgo.Record{Topic: "payment.events.retry", Headers: []kgo.RecordHeader{
		{Key: events.HeaderNotBefore, Value: []byte(now.Add(7 * time.Second).Format(time.RFC3339Nano))},
	}}
	if err := c.process(context.Background(), r); err != nil || waited != 7*time.Second {
		t.Fatalf("waited %v: %v", waited, err)
	}
	if DefaultBackoff(2) != 2*time.Second || DefaultBackoff(4) != 50*time.Second {
		t.Fatalf("backoff %v %v", DefaultBackoff(2), DefaultBackoff(4))
	}
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if err := SleepContext(ctx, time.Hour); err == nil {
		t.Fatal("sleep must stop with the context")
	}
	if err := SleepContext(context.Background(), 0); err != nil {
		t.Fatal(err)
	}
}
