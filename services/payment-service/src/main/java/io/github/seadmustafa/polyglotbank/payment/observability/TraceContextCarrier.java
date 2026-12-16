package io.github.seadmustafa.polyglotbank.payment.observability;

import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Hands the current trace to the transactional outbox (ADR 0013).
 *
 * <p>Each outbox row stores the W3C {@code traceparent} of the span that wrote it. The outbox
 * relay copies the column into a Kafka header, so consumers continue the same trace even though
 * the event leaves this service through the database rather than a call.
 */
@Component
public class TraceContextCarrier {

  private final Tracer tracer;
  private final Propagator propagator;

  @Autowired
  public TraceContextCarrier(ObjectProvider<Tracer> tracer, ObjectProvider<Propagator> propagator) {
    this(tracer.getIfAvailable(() -> Tracer.NOOP), propagator.getIfAvailable(() -> Propagator.NOOP));
  }

  TraceContextCarrier(Tracer tracer, Propagator propagator) {
    this.tracer = tracer;
    this.propagator = propagator;
  }

  /** The current span as a W3C {@code traceparent}, or null outside a trace. */
  public @Nullable String traceparent() {
    TraceContext context = tracer.currentTraceContext().context();
    if (context == null) {
      return null;
    }
    Map<String, String> carrier = new HashMap<>();
    propagator.inject(context, carrier, Map::put);
    return carrier.get("traceparent");
  }
}
