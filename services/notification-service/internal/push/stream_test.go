package push

import (
	"bufio"
	"context"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/notify"
)

// event is one parsed server-sent event.
type event struct{ id, name, data string }

// readEvents parses events from r until it ends, sending each to out; comments are skipped.
func readEvents(r io.Reader, out chan<- event) {
	defer close(out)
	sc := bufio.NewScanner(r)
	var e event
	for sc.Scan() {
		line := sc.Text()
		switch {
		case line == "":
			if e.name != "" {
				out <- e
			}
			e = event{}
		case strings.HasPrefix(line, ":"), strings.HasPrefix(line, "retry: "):
		case strings.HasPrefix(line, "id: "):
			e.id = strings.TrimPrefix(line, "id: ")
		case strings.HasPrefix(line, "event: "):
			e.name = strings.TrimPrefix(line, "event: ")
		case strings.HasPrefix(line, "data: "):
			e.data = strings.TrimPrefix(line, "data: ")
		}
	}
}

func await(t *testing.T, events <-chan event) event {
	t.Helper()
	select {
	case e, ok := <-events:
		if !ok {
			t.Fatal("stream ended")
		}
		return e
	case <-time.After(5 * time.Second):
		t.Fatal("no event within 5 s")
		return event{}
	}
}

// serve runs Serve behind a real http.Server whose WriteTimeout is far shorter than the stream,
// as in production: the stream must survive it.
func serve(t *testing.T, hub *Hub, opts StreamOptions) *httptest.Server {
	t.Helper()
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sub, err := hub.Subscribe("a")
		if err != nil {
			http.Error(w, err.Error(), http.StatusTooManyRequests)
			return
		}
		defer sub.Close()
		_ = Serve(r.Context(), w, sub, opts, time.Now)
	}))
	srv.Config.WriteTimeout = 200 * time.Millisecond
	srv.Start()
	t.Cleanup(srv.Close)
	return srv
}

func open(t *testing.T, url string) (*http.Response, <-chan event) {
	t.Helper()
	res, err := http.Get(url) //nolint:noctx // test client, closed in cleanup
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = res.Body.Close() })
	events := make(chan event, 16)
	go readEvents(res.Body, events)
	return res, events
}

func TestStreamPushesNotificationsPastTheServerWriteTimeout(t *testing.T) {
	hub := NewHub(5, 8)
	opts := DefaultStreamOptions
	opts.Heartbeat = 50 * time.Millisecond
	srv := serve(t, hub, opts)

	res, events := open(t, srv.URL)
	if ct := res.Header.Get("Content-Type"); ct != "text/event-stream" {
		t.Fatalf("Content-Type = %q", ct)
	}
	if res.Header.Get("X-Accel-Buffering") != "no" || res.Header.Get("Cache-Control") != "no-store" {
		t.Fatalf("headers = %v", res.Header)
	}
	if e := await(t, events); e.name != "ready" {
		t.Fatalf("first event = %+v, want ready", e)
	}

	// Well past the server's 200 ms WriteTimeout, with heartbeats in between.
	time.Sleep(600 * time.Millisecond)
	created := time.Date(2026, 12, 18, 9, 30, 0, 0, time.FixedZone("TRT", 3*3600))
	hub.Publish(notify.Notification{ID: "n1", CustomerID: "a", Kind: "TransferCompleted", Title: "Transfer sent",
		Body: "You sent 10.00 TRY to •••• 1234.", TransferID: "t1", CreatedAt: created})

	e := await(t, events)
	if e.name != "notification" || e.id != "n1" {
		t.Fatalf("event = %+v", e)
	}
	want := `{"notificationId":"n1","kind":"TransferCompleted","title":"Transfer sent","body":"You sent 10.00 TRY to •••• 1234.","transferId":"t1","createdAt":"2026-12-18T06:30:00Z"}`
	if e.data != want {
		t.Fatalf("data = %s\nwant   %s", e.data, want)
	}

	hub.Resync("a")
	if e := await(t, events); e.name != "resync" {
		t.Fatalf("event = %+v, want resync", e)
	}
}

func TestStreamEndsAtItsLifetimeAndLeavesTheHub(t *testing.T) {
	hub := NewHub(5, 8)
	opts := DefaultStreamOptions
	opts.Lifetime = 100 * time.Millisecond
	srv := serve(t, hub, opts)

	_, events := open(t, srv.URL)
	if e := await(t, events); e.name != "ready" {
		t.Fatalf("first event = %+v", e)
	}
	select {
	case _, ok := <-events:
		if ok {
			t.Fatal("no further event expected")
		}
	case <-time.After(5 * time.Second):
		t.Fatal("stream did not end at its lifetime")
	}
	deadline := time.Now().Add(2 * time.Second)
	for hub.Open() != 0 && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if hub.Open() != 0 {
		t.Fatal("ended stream still subscribed")
	}
}

func TestClientLeavingClosesTheSubscription(t *testing.T) {
	hub := NewHub(5, 8)
	srv := serve(t, hub, DefaultStreamOptions)
	ctx, cancel := context.WithCancel(context.Background())
	req, _ := http.NewRequestWithContext(ctx, http.MethodGet, srv.URL, nil)
	res, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	events := make(chan event, 4)
	go readEvents(res.Body, events)
	await(t, events)
	cancel()
	_ = res.Body.Close()
	deadline := time.Now().Add(2 * time.Second)
	for hub.Open() != 0 && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if hub.Open() != 0 {
		t.Fatal("subscription outlived its client")
	}
}

type fakeLoader map[string]notify.Notification

func (f fakeLoader) Get(_ context.Context, id string) (notify.Notification, bool, error) {
	n, ok := f[id]
	return n, ok, nil
}

func TestRelay(t *testing.T) {
	log := slog.New(slog.NewTextHandler(io.Discard, nil))
	hub := NewHub(5, 8)
	s, _ := hub.Subscribe("a")
	store := fakeLoader{"n1": {ID: "n1", CustomerID: "a"}}

	relay(context.Background(), Payload("a", "n1"), hub, store, log)
	if m := next(t, s); m.Notification.ID != "n1" {
		t.Fatalf("got %+v", m)
	}
	relay(context.Background(), Payload("b", "n9"), hub, store, log) // nobody listens for b
	relay(context.Background(), "garbage", hub, store, log)
	empty(t, s)
	relay(context.Background(), Payload("a", "missing"), hub, store, log)
	if m := next(t, s); !m.Resync {
		t.Fatalf("an unloadable notification must resync, got %+v", m)
	}
}
