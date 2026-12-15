// Package notify turns customer and payment events into notifications: a row the customer sees
// in the app and an e-mail that the dispatcher sends. Each event is applied exactly once: the
// inbox entry and its effects commit in one transaction.
package notify

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"

	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/events"
)

// Transfer is what the service remembers about a transfer to describe it later. Payment events
// after TransferInitiated carry only the new state.
type Transfer struct {
	TransferID      string
	CustomerID      string
	Amount          string
	Currency        string
	DestinationLast string
}

// Notification is one message for one customer.
type Notification struct {
	ID         string
	CustomerID string
	Kind       string
	Title      string
	Body       string
	TransferID string // empty when not about a transfer
	CreatedAt  time.Time
}

// Tx is the work available inside one event's transaction.
type Tx interface {
	SaveTransfer(ctx context.Context, t Transfer) error
	FindTransfer(ctx context.Context, transferID string) (Transfer, bool, error)
	AddNotification(ctx context.Context, n Notification) error
}

// Store applies an event once. Process runs fn in a transaction together with the inbox entry
// for eventID; when the event was already applied it returns false and does not call fn.
type Store interface {
	Process(ctx context.Context, eventID, topic, eventType string, fn func(Tx) error) (bool, error)
}

// ErrUnknownTransfer means a transfer event arrived before the TransferInitiated that
// describes it (possible after a DLQ replay). The event is retried later.
var ErrUnknownTransfer = errors.New("transfer not known yet")

// Handler applies events from customer.events and payment.events.
type Handler struct {
	store Store
	now   func() time.Time
	newID func() string
}

// NewHandler returns a handler writing to store.
func NewHandler(store Store, now func() time.Time, newID func() string) *Handler {
	return &Handler{store: store, now: now, newID: newID}
}

type customerPayload struct {
	CustomerID string `json:"customerId"`
	Reason     string `json:"reason"`
}

type transferInitiated struct {
	TransferID      string `json:"transferId"`
	CustomerID      string `json:"customerId"`
	DestinationIBAN string `json:"destinationIban"`
	Amount          struct {
		Amount   string `json:"amount"`
		Currency string `json:"currency"`
	} `json:"amount"`
}

type transferStateChanged struct {
	State         string `json:"state"`
	FailureReason string `json:"failureReason"`
}

// Handle applies one event. Malformed events fail permanently; everything else may be retried.
func (h *Handler) Handle(ctx context.Context, m events.Message) error {
	topic := m.SourceTopic()
	_, err := h.store.Process(ctx, m.EventID(), topic, m.EventType(), func(tx Tx) error {
		switch topic {
		case "customer.events":
			return h.customerEvent(ctx, tx, m)
		case "payment.events":
			return h.paymentEvent(ctx, tx, m)
		default:
			return nil
		}
	})
	return err
}

func decode(m events.Message, into any) error {
	if err := json.Unmarshal(m.Value, into); err != nil {
		return events.Permanent(fmt.Errorf("%s %s: %w", m.SourceTopic(), m.EventType(), err))
	}
	return nil
}

func (h *Handler) customerEvent(ctx context.Context, tx Tx, m events.Message) error {
	var p customerPayload
	if err := decode(m, &p); err != nil {
		return err
	}
	if p.CustomerID == "" {
		return events.Permanent(errors.New("customer event without customerId"))
	}
	var title, body string
	switch m.EventType() {
	case "CustomerRegistered":
		title, body = "Welcome to Polyglot Bank", "Verify your identity to open your first account."
	case "KycApproved":
		title, body = "Identity verified", "You can now open accounts and send money."
	case "KycRejected":
		title, body = "Identity check failed", "We could not verify your identity ("+humanize(p.Reason)+"). Please contact support."
	default:
		return nil
	}
	return tx.AddNotification(ctx, h.notification(p.CustomerID, m.EventType(), title, body, ""))
}

func (h *Handler) paymentEvent(ctx context.Context, tx Tx, m events.Message) error {
	switch m.EventType() {
	case "TransferInitiated":
		var p transferInitiated
		if err := decode(m, &p); err != nil {
			return err
		}
		if p.TransferID == "" || p.CustomerID == "" {
			return events.Permanent(errors.New("TransferInitiated without ids"))
		}
		return tx.SaveTransfer(ctx, Transfer{
			TransferID:      p.TransferID,
			CustomerID:      p.CustomerID,
			Amount:          trimAmount(p.Amount.Amount),
			Currency:        p.Amount.Currency,
			DestinationLast: last4(p.DestinationIBAN),
		})
	case "TransferStateChanged":
		var p transferStateChanged
		if err := decode(m, &p); err != nil {
			return err
		}
		title, body, ok := transferText(p)
		if !ok {
			return nil // intermediate states are not worth a message
		}
		t, found, err := tx.FindTransfer(ctx, m.Key)
		if err != nil {
			return err
		}
		if !found {
			return ErrUnknownTransfer
		}
		what := fmt.Sprintf("%s %s to •••• %s", t.Amount, t.Currency, t.DestinationLast)
		return tx.AddNotification(ctx, h.notification(t.CustomerID, "Transfer"+titleCase(p.State), title, fmt.Sprintf(body, what), t.TransferID))
	default:
		return nil
	}
}

func transferText(p transferStateChanged) (title, body string, ok bool) {
	switch p.State {
	case "COMPLETED":
		return "Transfer sent", "You sent %s.", true
	case "FAILED":
		return "Transfer failed", "Your transfer of %s was not sent (" + humanize(p.FailureReason) + "). No money left your account.", true
	case "REJECTED":
		return "Transfer declined", "Your transfer of %s was declined. No money left your account.", true
	case "HELD_FOR_REVIEW":
		return "Transfer under review", "Your transfer of %s is being checked by our team. We will let you know.", true
	default:
		return "", "", false
	}
}

func (h *Handler) notification(customerID, kind, title, body, transferID string) Notification {
	return Notification{
		ID: h.newID(), CustomerID: customerID, Kind: kind, Title: title, Body: body,
		TransferID: transferID, CreatedAt: h.now().UTC(),
	}
}

// humanize turns INSUFFICIENT_FUNDS into "insufficient funds".
func humanize(code string) string {
	if code == "" {
		return "no reason given"
	}
	return strings.ToLower(strings.ReplaceAll(code, "_", " "))
}

// titleCase turns HELD_FOR_REVIEW into HeldForReview.
func titleCase(state string) string {
	var b strings.Builder
	for _, part := range strings.Split(strings.ToLower(state), "_") {
		if part != "" {
			b.WriteString(strings.ToUpper(part[:1]) + part[1:])
		}
	}
	return b.String()
}

// trimAmount drops trailing zeros beyond two decimals: 20.0000 -> 20.00.
func trimAmount(amount string) string {
	whole, frac, found := strings.Cut(amount, ".")
	if !found {
		return whole + ".00"
	}
	frac = strings.TrimRight(frac, "0")
	for len(frac) < 2 {
		frac += "0"
	}
	return whole + "." + frac
}

func last4(iban string) string {
	compact := strings.ReplaceAll(iban, " ", "")
	if len(compact) <= 4 {
		return compact
	}
	return compact[len(compact)-4:]
}
