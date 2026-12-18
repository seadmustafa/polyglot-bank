// Package push delivers new notifications to the browsers that are listening for them.
//
// A notification is written by whichever replica consumed its event, while the customer's
// browser may hold a stream open on another replica. The write therefore calls pg_notify in its
// own transaction; PostgreSQL delivers that only after the commit, in commit order, to every
// replica that listens. Each replica's Listener turns the payload into a Notification and hands
// it to the Hub, which fans it out to that customer's open streams on this replica.
//
// A stream is a hint, never the record: the notifications table is. When a replica may have
// missed messages (the listener reconnected, or a slow stream's buffer filled), it tells the
// affected streams to resync, and the browser reloads its list.
package push

import (
	"errors"
	"sync"

	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/notify"
)

// ErrTooManyStreams means the customer already holds the most streams one replica serves them.
var ErrTooManyStreams = errors.New("too many open streams for this customer")

// Message is what a stream receives: a new notification, or Resync when it may have missed some.
type Message struct {
	Notification notify.Notification
	Resync       bool
}

// Hub fans notifications out to the open streams of each customer.
type Hub struct {
	// MaxPerCustomer caps the streams one customer may hold on this replica (browser tabs).
	MaxPerCustomer int
	// Buffer is each stream's queue length; a stream that falls this far behind gets a resync.
	Buffer int

	mu   sync.Mutex
	subs map[string]map[*Subscription]struct{}
}

// NewHub returns a hub with the given limits.
func NewHub(maxPerCustomer, buffer int) *Hub {
	return &Hub{MaxPerCustomer: maxPerCustomer, Buffer: buffer, subs: map[string]map[*Subscription]struct{}{}}
}

// Subscription is one open stream.
type Subscription struct {
	C        <-chan Message
	c        chan Message
	customer string
	hub      *Hub
	// behind is set when a message was dropped; the next delivery is a resync instead.
	behind bool
}

// Subscribe opens a stream for customerID. Close it when the stream ends.
func (h *Hub) Subscribe(customerID string) (*Subscription, error) {
	h.mu.Lock()
	defer h.mu.Unlock()
	set := h.subs[customerID]
	if len(set) >= h.MaxPerCustomer {
		return nil, ErrTooManyStreams
	}
	if set == nil {
		set = map[*Subscription]struct{}{}
		h.subs[customerID] = set
	}
	c := make(chan Message, h.Buffer)
	s := &Subscription{C: c, c: c, customer: customerID, hub: h}
	set[s] = struct{}{}
	return s, nil
}

// Close removes the stream from the hub. It is safe to call twice.
func (s *Subscription) Close() {
	h := s.hub
	h.mu.Lock()
	defer h.mu.Unlock()
	set := h.subs[s.customer]
	delete(set, s)
	if len(set) == 0 {
		delete(h.subs, s.customer)
	}
}

// Wants reports whether any stream on this replica listens for customerID, so the listener can
// skip loading notifications nobody here is waiting for.
func (h *Hub) Wants(customerID string) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	return len(h.subs[customerID]) > 0
}

// Publish hands n to every open stream of its customer. It never blocks: a stream whose queue is
// full loses the message and is told to resync once it has room again.
func (h *Hub) Publish(n notify.Notification) {
	h.mu.Lock()
	defer h.mu.Unlock()
	for s := range h.subs[n.CustomerID] {
		s.deliver(Message{Notification: n})
	}
}

// Resync tells customerID's open streams that they may have missed messages.
func (h *Hub) Resync(customerID string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	for s := range h.subs[customerID] {
		s.deliver(Message{Resync: true})
	}
}

// ResyncAll tells every open stream that it may have missed messages.
func (h *Hub) ResyncAll() {
	h.mu.Lock()
	defer h.mu.Unlock()
	for _, set := range h.subs {
		for s := range set {
			s.deliver(Message{Resync: true})
		}
	}
}

// deliver must run under the hub's lock.
func (s *Subscription) deliver(m Message) {
	if s.behind {
		m = Message{Resync: true}
	}
	select {
	case s.c <- m:
		s.behind = false
	default:
		s.behind = true
	}
}

// Open counts the streams open on this replica (metrics and tests).
func (h *Hub) Open() int {
	h.mu.Lock()
	defer h.mu.Unlock()
	n := 0
	for _, set := range h.subs {
		n += len(set)
	}
	return n
}
