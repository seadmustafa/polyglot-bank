package notify

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"

	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/events"
)

// memStore is an in-memory Store with the same once-only semantics as the database.
type memStore struct {
	inbox         map[string]bool
	transfers     map[string]Transfer
	notifications []Notification
	failFind      error
}

func newMem() *memStore { return &memStore{inbox: map[string]bool{}, transfers: map[string]Transfer{}} }

func (s *memStore) Process(_ context.Context, id, _, _ string, fn func(Tx) error) (bool, error) {
	if s.inbox[id] {
		return false, nil
	}
	staged := &memTx{s: s, transfers: map[string]Transfer{}}
	if err := fn(staged); err != nil {
		return false, err // nothing staged is kept: a rollback
	}
	for k, v := range staged.transfers {
		s.transfers[k] = v
	}
	s.notifications = append(s.notifications, staged.notifications...)
	s.inbox[id] = true
	return true, nil
}

type memTx struct {
	s             *memStore
	transfers     map[string]Transfer
	notifications []Notification
}

func (t *memTx) SaveTransfer(_ context.Context, tr Transfer) error {
	t.transfers[tr.TransferID] = tr
	return nil
}
func (t *memTx) FindTransfer(_ context.Context, id string) (Transfer, bool, error) {
	if t.s.failFind != nil {
		return Transfer{}, false, t.s.failFind
	}
	tr, ok := t.s.transfers[id]
	return tr, ok, nil
}
func (t *memTx) AddNotification(_ context.Context, n Notification) error {
	t.notifications = append(t.notifications, n)
	return nil
}

func msg(topic, eventType, id, key, value string) events.Message {
	return events.Message{Topic: topic, Key: key, Value: []byte(value), Headers: map[string]string{"id": id, "eventType": eventType}}
}

func handler(s Store) *Handler {
	n := 0
	return NewHandler(s, func() time.Time { return time.Unix(100, 0) }, func() string { n++; return "n" + string(rune('0'+n)) })
}

func TestCustomerEventsBecomeNotificationsOnce(t *testing.T) {
	s := newMem()
	h := handler(s)
	ctx := context.Background()
	for _, m := range []events.Message{
		msg("customer.events", "CustomerRegistered", "e1", "c1", `{"customerId":"c1"}`),
		msg("customer.events", "KycApproved", "e2", "c1", `{"customerId":"c1"}`),
		msg("customer.events", "KycApproved", "e2", "c1", `{"customerId":"c1"}`), // redelivered
		msg("customer.events", "KycRejected", "e3", "c2", `{"customerId":"c2","reason":"SELFIE_MISMATCH"}`),
		msg("customer.events", "SomethingNew", "e4", "c1", `{"customerId":"c1"}`),
		msg("ledger.events", "AccountOpened", "e5", "a1", `{}`),
	} {
		if err := h.Handle(ctx, m); err != nil {
			t.Fatal(err)
		}
	}
	if len(s.notifications) != 3 {
		t.Fatalf("want 3 notifications, got %+v", s.notifications)
	}
	if s.notifications[1].Title != "Identity verified" || !strings.Contains(s.notifications[2].Body, "selfie mismatch") {
		t.Fatalf("unexpected texts: %+v", s.notifications)
	}
	if s.notifications[0].CreatedAt != time.Unix(100, 0).UTC() || s.notifications[0].Kind != "CustomerRegistered" {
		t.Fatalf("unexpected metadata: %+v", s.notifications[0])
	}
}

func TestTransfersAreDescribedFromTheirInitiatedEvent(t *testing.T) {
	s := newMem()
	h := handler(s)
	ctx := context.Background()
	initiated := `{"transferId":"t1","customerId":"c1","destinationIban":"TR97 0099 9000 0000 1000 0000 02","amount":{"amount":"20.0000","currency":"TRY"}}`
	steps := []events.Message{
		msg("payment.events", "TransferInitiated", "p1", "t1", initiated),
		msg("payment.events", "TransferStateChanged", "p2", "t1", `{"state":"SCREENING"}`),
		msg("payment.events", "TransferStateChanged", "p3", "t1", `{"state":"COMPLETED"}`),
	}
	for _, m := range steps {
		if err := h.Handle(ctx, m); err != nil {
			t.Fatal(err)
		}
	}
	if len(s.notifications) != 1 {
		t.Fatalf("only the final state deserves a message: %+v", s.notifications)
	}
	n := s.notifications[0]
	if n.Title != "Transfer sent" || n.Body != "You sent 20.00 TRY to •••• 0002." || n.TransferID != "t1" || n.Kind != "TransferCompleted" {
		t.Fatalf("unexpected notification %+v", n)
	}

	for _, c := range [][2]string{{"FAILED", "Transfer failed"}, {"REJECTED", "Transfer declined"}, {"HELD_FOR_REVIEW", "Transfer under review"}} {
		state, title := c[0], c[1]
		s.notifications = nil
		if err := h.Handle(ctx, msg("payment.events", "TransferStateChanged", "x-"+state, "t1",
			`{"state":"`+state+`","failureReason":"INSUFFICIENT_FUNDS"}`)); err != nil {
			t.Fatal(err)
		}
		if len(s.notifications) != 1 || s.notifications[0].Title != title {
			t.Fatalf("%s: %+v", state, s.notifications)
		}
	}
	if !strings.Contains(s.notifications[0].Body, "being checked") {
		t.Fatalf("held text: %q", s.notifications[0].Body)
	}
}

func TestOutOfOrderAndMalformedEvents(t *testing.T) {
	s := newMem()
	h := handler(s)
	ctx := context.Background()

	err := h.Handle(ctx, msg("payment.events", "TransferStateChanged", "o1", "unknown", `{"state":"COMPLETED"}`))
	if !errors.Is(err, ErrUnknownTransfer) || errors.Is(err, events.ErrPermanent) {
		t.Fatalf("an unknown transfer must be retried, got %v", err)
	}
	if s.inbox["o1"] {
		t.Fatal("a failed event must not be marked as applied")
	}
	for _, m := range []events.Message{
		msg("customer.events", "KycApproved", "m1", "c1", `{`),
		msg("customer.events", "KycApproved", "m2", "c1", `{}`),
		msg("payment.events", "TransferInitiated", "m3", "t9", `{"transferId":"t9"}`),
		msg("payment.events", "TransferInitiated", "m4", "t9", `[`),
		msg("payment.events", "TransferStateChanged", "m5", "t9", `"`),
	} {
		if err := h.Handle(ctx, m); !errors.Is(err, events.ErrPermanent) {
			t.Fatalf("%s must fail permanently, got %v", m.EventID(), err)
		}
	}
	s.failFind = errors.New("db down")
	if err := h.Handle(ctx, msg("payment.events", "TransferStateChanged", "o2", "t1", `{"state":"FAILED"}`)); err == nil || errors.Is(err, events.ErrPermanent) {
		t.Fatalf("a database error is retryable, got %v", err)
	}
	if err := h.Handle(ctx, msg("payment.events", "Unknown", "o3", "t1", `{}`)); err != nil {
		t.Fatal(err)
	}
}

func TestFormatting(t *testing.T) {
	cases := map[string]string{"20": "20.00", "20.5000": "20.50", "0.1234": "0.1234", "7.10": "7.10"}
	for in, want := range cases {
		if got := trimAmount(in); got != want {
			t.Errorf("trimAmount(%s) = %s, want %s", in, got, want)
		}
	}
	if last4("AB1") != "AB1" || titleCase("HELD_FOR_REVIEW") != "HeldForReview" || humanize("") != "no reason given" {
		t.Fatal("helpers")
	}
}
