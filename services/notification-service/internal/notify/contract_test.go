package notify

import (
	"context"
	"encoding/json"
	"os"
	"testing"
)

// The consumer half of the contract in contracts/consumers/notification-service.json: every
// example there is handled without error and produces a notification. The producer half runs in
// the end-to-end job (scripts/verify-contracts.py), against the events actually published.
func TestHandlesEveryContractedExample(t *testing.T) {
	raw, err := os.ReadFile("../../../../contracts/consumers/notification-service.json")
	if err != nil {
		t.Fatal(err)
	}
	var contract struct {
		Messages []struct {
			Topic     string          `json:"topic"`
			EventType string          `json:"eventType"`
			Example   json.RawMessage `json:"example"`
		} `json:"messages"`
	}
	if err := json.Unmarshal(raw, &contract); err != nil {
		t.Fatal(err)
	}
	if len(contract.Messages) == 0 {
		t.Fatal("the contract lists no messages")
	}
	store := newMem()
	h := handler(store)
	// Examples run in file order, so TransferInitiated has been seen before its state changes,
	// as Kafka's per-key ordering guarantees in production.
	const customer = "6f1d2a4e-0b7c-4c1e-9a2b-3c4d5e6f7a8b"
	const transfer = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
	for i, m := range contract.Messages {
		key := transfer
		if m.Topic == "customer.events" {
			key = customer
		}
		before := len(store.notifications)
		err := h.Handle(context.Background(), msg(m.Topic, m.EventType, "contract-"+m.EventType, key, string(m.Example)))
		if err != nil {
			t.Errorf("%s %s: %v", m.Topic, m.EventType, err)
			continue
		}
		if m.EventType != "TransferInitiated" && len(store.notifications) == before {
			t.Errorf("message %d, %s: no notification", i, m.EventType)
		}
	}
}
