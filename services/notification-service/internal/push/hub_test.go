package push

import (
	"errors"
	"testing"

	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/notify"
)

func note(customer, id string) notify.Notification {
	return notify.Notification{ID: id, CustomerID: customer, Kind: "TransferCompleted"}
}

func next(t *testing.T, s *Subscription) Message {
	t.Helper()
	select {
	case m := <-s.C:
		return m
	default:
		t.Fatal("no message waiting")
		return Message{}
	}
}

func empty(t *testing.T, s *Subscription) {
	t.Helper()
	select {
	case m := <-s.C:
		t.Fatalf("unexpected message %+v", m)
	default:
	}
}

func TestPublishReachesOnlyTheCustomersStreams(t *testing.T) {
	hub := NewHub(5, 4)
	a1, _ := hub.Subscribe("a")
	a2, _ := hub.Subscribe("a")
	b, _ := hub.Subscribe("b")

	hub.Publish(note("a", "n1"))

	for _, s := range []*Subscription{a1, a2} {
		if m := next(t, s); m.Resync || m.Notification.ID != "n1" {
			t.Fatalf("got %+v, want n1", m)
		}
	}
	empty(t, b)
}

func TestStreamsPerCustomerAreCapped(t *testing.T) {
	hub := NewHub(2, 1)
	first, _ := hub.Subscribe("a")
	if _, err := hub.Subscribe("a"); err != nil {
		t.Fatal(err)
	}
	if _, err := hub.Subscribe("a"); !errors.Is(err, ErrTooManyStreams) {
		t.Fatalf("third stream: err = %v, want ErrTooManyStreams", err)
	}
	if _, err := hub.Subscribe("b"); err != nil {
		t.Fatalf("another customer is not capped by a's streams: %v", err)
	}
	first.Close()
	first.Close() // twice is harmless
	if _, err := hub.Subscribe("a"); err != nil {
		t.Fatalf("a closed stream frees its slot: %v", err)
	}
}

func TestAFullStreamGetsOneResyncInsteadOfWhatItMissed(t *testing.T) {
	hub := NewHub(5, 1)
	s, _ := hub.Subscribe("a")

	hub.Publish(note("a", "n1")) // fills the buffer
	hub.Publish(note("a", "n2")) // dropped
	hub.Publish(note("a", "n3")) // dropped

	if m := next(t, s); m.Notification.ID != "n1" {
		t.Fatalf("first = %+v, want n1", m)
	}
	empty(t, s)
	hub.Publish(note("a", "n4")) // room again: the stream learns it missed something
	if m := next(t, s); !m.Resync {
		t.Fatalf("after a drop = %+v, want resync", m)
	}
	hub.Publish(note("a", "n5"))
	if m := next(t, s); m.Resync || m.Notification.ID != "n5" {
		t.Fatalf("after the resync = %+v, want n5", m)
	}
}

func TestResyncAllAndWants(t *testing.T) {
	hub := NewHub(5, 2)
	a, _ := hub.Subscribe("a")
	b, _ := hub.Subscribe("b")
	if !hub.Wants("a") || hub.Wants("c") {
		t.Fatal("Wants should be true only for customers with a stream")
	}
	hub.ResyncAll()
	for _, s := range []*Subscription{a, b} {
		if m := next(t, s); !m.Resync {
			t.Fatalf("got %+v, want resync", m)
		}
	}
	hub.Resync("a")
	if m := next(t, a); !m.Resync {
		t.Fatalf("got %+v, want resync", m)
	}
	empty(t, b)
	a.Close()
	b.Close()
	if hub.Open() != 0 || hub.Wants("a") {
		t.Fatal("closed streams must leave the hub")
	}
}
