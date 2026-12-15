// Package events describes the Kafka records the notification service reads: outbox events
// relayed by Debezium, with the event id and type in headers and the JSON payload as the value.
package events

import (
	"errors"
	"fmt"
	"strings"
)

// Retry metadata carried in headers on retry and dead-letter topics.
const (
	HeaderAttempt       = "x-attempt"
	HeaderOriginalTopic = "x-original-topic"
	HeaderNotBefore     = "x-not-before"
	HeaderError         = "x-error"
)

// Message is one Kafka record, decoupled from the client library.
type Message struct {
	Topic     string
	Partition int32
	Offset    int64
	Key       string
	Value     []byte
	Headers   map[string]string
}

// header returns a header value with any JSON string quoting removed.
func (m Message) header(name string) string {
	return strings.Trim(m.Headers[name], `"`)
}

// EventID is the outbox row id that Debezium copies into the "id" header. Records without it
// fall back to their position, which is unique per topic.
func (m Message) EventID() string {
	if id := m.header("id"); id != "" {
		return id
	}
	return fmt.Sprintf("%s/%d/%d", m.SourceTopic(), m.Partition, m.Offset)
}

// EventType is the outbox "type" column, copied into the "eventType" header.
func (m Message) EventType() string { return m.header("eventType") }

// SourceTopic is the topic the event was first published to, also on retry and DLQ topics.
func (m Message) SourceTopic() string {
	if original := m.header(HeaderOriginalTopic); original != "" {
		return original
	}
	return m.Topic
}

// ErrPermanent marks failures that a retry cannot fix, such as a malformed payload. Such
// events go straight to the dead-letter topic.
var ErrPermanent = errors.New("permanent failure")

// Permanent wraps err so that errors.Is(err, ErrPermanent) holds.
func Permanent(err error) error { return fmt.Errorf("%w: %w", ErrPermanent, err) }
