package broker

import (
	"context"
	"errors"
	"sync"
	"testing"

	"github.com/twmb/franz-go/pkg/kgo"
	"go.opentelemetry.io/otel"
	"go.opentelemetry.io/otel/codes"
	"go.opentelemetry.io/otel/propagation"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
	"go.opentelemetry.io/otel/sdk/trace/tracetest"
	"go.opentelemetry.io/otel/trace"

	"github.com/seadmustafa/polyglot-bank/services/notification-service/internal/events"
)

const producerTraceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"

// tracing installs an in-memory tracer for one test and restores the globals after it.
func tracing(t *testing.T) *tracetest.SpanRecorder {
	t.Helper()
	spans := tracetest.NewSpanRecorder()
	tp := sdktrace.NewTracerProvider(sdktrace.WithSpanProcessor(spans))
	prevTP, prevProp := otel.GetTracerProvider(), otel.GetTextMapPropagator()
	otel.SetTracerProvider(tp)
	otel.SetTextMapPropagator(propagation.TraceContext{})
	t.Cleanup(func() {
		_ = tp.Shutdown(context.Background())
		otel.SetTracerProvider(prevTP)
		otel.SetTextMapPropagator(prevProp)
	})
	return spans
}

// traceSeer records the trace each handled event ran in.
type traceSeer struct {
	mu     sync.Mutex
	traces []trace.TraceID
	fail   error
}

func (s *traceSeer) Handle(ctx context.Context, _ events.Message) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.traces = append(s.traces, trace.SpanContextFromContext(ctx).TraceID())
	return s.fail
}

func (s *traceSeer) seen() []trace.TraceID {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]trace.TraceID(nil), s.traces...)
}

func produceTraced(t *testing.T, cl *kgo.Client, id string) {
	t.Helper()
	rec := &kgo.Record{Topic: "payment.events", Key: []byte("t-1"), Value: []byte(`{}`), Headers: []kgo.RecordHeader{
		{Key: "id", Value: []byte(id)}, {Key: "eventType", Value: []byte("TransferStateChanged")},
		{Key: "traceparent", Value: []byte(producerTraceparent)},
	}}
	if err := cl.ProduceSync(context.Background(), rec).FirstErr(); err != nil {
		t.Fatal(err)
	}
}

func TestEventsAreHandledInTheProducersTrace(t *testing.T) {
	spans := tracing(t)
	addrs := cluster(t)
	produceTraced(t, client(t, addrs, ""), "e-traced")
	h := &traceSeer{}
	stop := run(t, client(t, addrs, "g-trace", "payment.events"), h)
	eventually(t, "the event", func() bool { return len(h.seen()) == 1 })
	stop()

	want, _ := trace.TraceIDFromHex("4bf92f3577b34da6a3ce929d0e0e4736")
	if got := h.seen()[0]; got != want {
		t.Fatalf("handled in trace %s, want the producer's %s", got, want)
	}
	ended := spans.Ended()
	if len(ended) != 1 {
		t.Fatalf("want one consumer span, got %d", len(ended))
	}
	s := ended[0]
	if s.Name() != "process payment.events" || s.SpanKind() != trace.SpanKindConsumer {
		t.Fatalf("unexpected span %q kind %v", s.Name(), s.SpanKind())
	}
	if s.Parent().SpanID().String() != "00f067aa0ba902b7" {
		t.Fatalf("span parent %s, want the outbox's span", s.Parent().SpanID())
	}
	if s.Status().Code == codes.Error {
		t.Fatalf("handled event marked as an error: %+v", s.Status())
	}
}

func TestFailedEventsKeepTheirTraceThroughRetriesAndTheDeadLetterTopic(t *testing.T) {
	spans := tracing(t)
	addrs := cluster(t)
	produceTraced(t, client(t, addrs, ""), "e-traced-poison")
	h := &traceSeer{fail: events.Permanent(errors.New("bad json"))}
	stop := run(t, client(t, addrs, "g-trace-poison", "payment.events"), h)
	var dead []*kgo.Record
	eventually(t, "the dead letter", func() bool { dead = drain(t, addrs, "payment.events.dlq"); return len(dead) == 1 })
	stop()

	if got := header(dead[0], "traceparent"); got != producerTraceparent {
		t.Fatalf("dead letter lost the trace: traceparent %q", got)
	}
	ended := spans.Ended()
	if len(ended) != 1 || ended[0].Status().Code != codes.Error {
		t.Fatalf("want one failed consumer span, got %d", len(ended))
	}
	var routed string
	for _, kv := range ended[0].Attributes() {
		if kv.Key == "pb.event.routed_to" {
			routed = kv.Value.AsString()
		}
	}
	if routed != "payment.events.dlq" {
		t.Fatalf("span says routed to %q", routed)
	}
}

func TestEventsWithoutATraceStartANewOne(t *testing.T) {
	spans := tracing(t)
	addrs := cluster(t)
	produce(t, client(t, addrs, ""), "payment.events", "e-untraced")
	h := &traceSeer{}
	stop := run(t, client(t, addrs, "g-untraced", "payment.events"), h)
	eventually(t, "the event", func() bool { return len(h.seen()) == 1 })
	stop()
	if !h.seen()[0].IsValid() {
		t.Fatal("handler ran with no trace")
	}
	if ended := spans.Ended(); len(ended) != 1 || ended[0].Parent().IsValid() {
		t.Fatal("want one root consumer span")
	}
}

func TestConsumerGroupNameDefaults(t *testing.T) {
	if got := (&Consumer{}).group(); got != "unknown" {
		t.Fatalf("group() = %q", got)
	}
	if got := (&Consumer{Group: "g"}).group(); got != "g" {
		t.Fatalf("group() = %q", got)
	}
}
