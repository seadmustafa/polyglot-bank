package events

import (
	"errors"
	"testing"
)

func TestHeadersAndFallbacks(t *testing.T) {
	m := Message{Topic: "payment.events.retry", Partition: 2, Offset: 7, Headers: map[string]string{
		"id": `"e-1"`, "eventType": "TransferInitiated", HeaderOriginalTopic: "payment.events",
	}}
	if m.EventID() != "e-1" || m.EventType() != "TransferInitiated" || m.SourceTopic() != "payment.events" {
		t.Fatalf("unexpected %q %q %q", m.EventID(), m.EventType(), m.SourceTopic())
	}
	bare := Message{Topic: "customer.events", Partition: 1, Offset: 9, Headers: map[string]string{}}
	if bare.EventID() != "customer.events/1/9" || bare.SourceTopic() != "customer.events" {
		t.Fatalf("unexpected fallback %q %q", bare.EventID(), bare.SourceTopic())
	}
}

func TestPermanentWrapsTheCause(t *testing.T) {
	cause := errors.New("bad json")
	err := Permanent(cause)
	if !errors.Is(err, ErrPermanent) || !errors.Is(err, cause) {
		t.Fatalf("lost a cause: %v", err)
	}
}
