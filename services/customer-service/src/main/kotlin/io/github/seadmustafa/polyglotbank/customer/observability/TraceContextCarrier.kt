package io.github.seadmustafa.polyglotbank.customer.observability

import io.micrometer.tracing.Tracer
import io.micrometer.tracing.propagation.Propagator
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component

/**
 * Hands the current trace to the transactional outbox (ADR 0013).
 *
 * Each outbox row stores the W3C `traceparent` of the span that wrote it. The outbox relay copies
 * the column into a Kafka header, so consumers continue the same trace even though the event
 * leaves this service through the database rather than a call.
 */
@Component
class TraceContextCarrier internal constructor(
    private val tracer: Tracer,
    private val propagator: Propagator,
) {
    @Autowired
    constructor(tracer: ObjectProvider<Tracer>, propagator: ObjectProvider<Propagator>) : this(
        tracer.getIfAvailable { Tracer.NOOP },
        propagator.getIfAvailable { Propagator.NOOP },
    )

    /** The current span as a W3C `traceparent`, or null outside a trace. */
    fun traceparent(): String? {
        val context = tracer.currentTraceContext().context() ?: return null
        val carrier = HashMap<String, String>()
        propagator.inject(context, carrier) { map, key, value -> map?.put(key, value) }
        return carrier["traceparent"]
    }
}
