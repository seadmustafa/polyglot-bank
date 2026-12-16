package io.github.seadmustafa.polyglotbank.customer.observability

import io.micrometer.tracing.Tracer
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext
import io.micrometer.tracing.otel.bridge.OtelPropagator
import io.micrometer.tracing.otel.bridge.OtelTracer
import io.micrometer.tracing.propagation.Propagator
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.propagation.ContextPropagators
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.SpanProcessor
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.StaticListableBeanFactory

class TraceContextCarrierTest {
    // The SDK hands out a no-op tracer when no processor would see the spans.
    private val record =
        object : SpanProcessor {
            override fun onStart(parent: Context, span: ReadWriteSpan) = Unit

            override fun isStartRequired() = true

            override fun onEnd(span: ReadableSpan) = Unit

            override fun isEndRequired() = false
        }
    private val provider = SdkTracerProvider.builder().addSpanProcessor(record).build()
    private val otel = provider.get("test")
    private val tracer: Tracer = OtelTracer(otel, OtelCurrentTraceContext()) { }
    private val propagator: Propagator =
        OtelPropagator(ContextPropagators.create(W3CTraceContextPropagator.getInstance()), otel)

    @AfterEach
    fun close() = provider.close()

    @Test
    fun `writes the current span as a traceparent`() {
        val carrier = TraceContextCarrier(tracer, propagator)
        val span = tracer.nextSpan().name("write").start()
        try {
            tracer.withSpan(span).use {
                // Sampled, and the W3C level 2 "random trace id" flag may be set as well.
                assertThat(carrier.traceparent())
                    .matches("^00-${span.context().traceId()}-${span.context().spanId()}-0[13]$")
            }
        } finally {
            span.end()
        }
    }

    @Test
    fun `is empty outside a trace`() {
        assertThat(TraceContextCarrier(tracer, propagator).traceparent()).isNull()
    }

    @Test
    fun `falls back to no tracing when the application has none`() {
        val none = StaticListableBeanFactory()
        val carrier = TraceContextCarrier(none.getBeanProvider(Tracer::class.java), none.getBeanProvider(Propagator::class.java))
        assertThat(carrier.traceparent()).isNull()
    }
}
