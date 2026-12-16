package io.github.seadmustafa.polyglotbank.payment.observability;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.micrometer.tracing.propagation.Propagator;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

class TraceContextCarrierTest {

  /** The SDK hands out a no-op tracer when no processor would see the spans. */
  private static final SpanProcessor RECORD =
      new SpanProcessor() {
        @Override
        public void onStart(Context parent, ReadWriteSpan span) {}

        @Override
        public boolean isStartRequired() {
          return true;
        }

        @Override
        public void onEnd(ReadableSpan span) {}

        @Override
        public boolean isEndRequired() {
          return false;
        }
      };

  private final SdkTracerProvider provider =
      SdkTracerProvider.builder().addSpanProcessor(RECORD).build();
  private final io.opentelemetry.api.trace.Tracer otel = provider.get("test");
  private final Tracer tracer =
      new OtelTracer(otel, new OtelCurrentTraceContext(), event -> {});
  private final Propagator propagator =
      new OtelPropagator(ContextPropagators.create(W3CTraceContextPropagator.getInstance()), otel);

  @AfterEach
  void close() {
    provider.close();
  }

  @Test
  void writesTheCurrentSpanAsATraceparent() {
    TraceContextCarrier carrier = new TraceContextCarrier(tracer, propagator);
    Span span = tracer.nextSpan().name("write").start();
    Tracer.SpanInScope scope = tracer.withSpan(span);
    try {
      // Sampled, and the W3C level 2 "random trace id" flag may be set as well.
      assertThat(carrier.traceparent())
          .matches(
              "^00-" + span.context().traceId() + "-" + span.context().spanId() + "-0[13]$");
    } finally {
      scope.close();
      span.end();
    }
  }

  @Test
  void isEmptyOutsideATrace() {
    assertThat(new TraceContextCarrier(tracer, propagator).traceparent()).isNull();
  }

  @Test
  void fallsBackToNoTracingWhenTheApplicationHasNone() {
    StaticListableBeanFactory none = new StaticListableBeanFactory();
    TraceContextCarrier carrier =
        new TraceContextCarrier(
            none.getBeanProvider(Tracer.class), none.getBeanProvider(Propagator.class));
    assertThat(carrier.traceparent()).isNull();
  }
}
