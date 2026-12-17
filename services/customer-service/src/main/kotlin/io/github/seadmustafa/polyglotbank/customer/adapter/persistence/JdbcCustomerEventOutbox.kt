package io.github.seadmustafa.polyglotbank.customer.adapter.persistence

import io.github.seadmustafa.polyglotbank.customer.domain.CustomerEvent
import io.github.seadmustafa.polyglotbank.customer.domain.CustomerEventOutbox
import io.github.seadmustafa.polyglotbank.customer.observability.TraceContextCarrier
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper
import java.sql.Timestamp
import java.util.UUID

/**
 * Writes events to the outbox table. It refuses to run outside a transaction, so an event can
 * never be stored without the state change that caused it (or the other way round).
 */
@Repository
class JdbcCustomerEventOutbox(
    private val jdbc: JdbcClient,
    private val json: JsonMapper,
    private val trace: TraceContextCarrier,
) : CustomerEventOutbox {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun append(events: List<CustomerEvent>) {
        for (event in events) {
            jdbc
                .sql(
                    """
                    INSERT INTO outbox
                        (id, aggregatetype, aggregateid, type, payload, occurred_at, traceparent)
                    VALUES (:id, 'customer', :aggregateId, :type, CAST(:payload AS JSONB), :occurredAt,
                            :traceparent)
                    """.trimIndent(),
                ).param("id", UUID.randomUUID())
                .param("aggregateId", event.customerId.toString())
                .param("type", requireNotNull(event::class.simpleName))
                .param("payload", json.writeValueAsString(payloadOf(event)))
                .param("occurredAt", Timestamp.from(event.occurredAt))
                .param("traceparent", trace.traceparent())
                .update()
        }
    }

    /** Payloads carry ids and codes only: no personal data leaves through events. */
    private fun payloadOf(event: CustomerEvent): Map<String, Any> =
        when (event) {
            is CustomerEvent.CustomerRegistered -> mapOf("customerId" to event.customerId)
            is CustomerEvent.KycApproved -> mapOf("customerId" to event.customerId)
            is CustomerEvent.KycRejected -> mapOf("customerId" to event.customerId, "reason" to event.reason.name)
        }
}
