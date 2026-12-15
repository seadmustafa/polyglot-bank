package io.github.seadmustafa.polyglotbank.customer.application

import io.github.seadmustafa.polyglotbank.customer.adapter.kyc.StubKycVerifier
import io.github.seadmustafa.polyglotbank.customer.domain.Customer
import io.github.seadmustafa.polyglotbank.customer.domain.CustomerEvent
import io.github.seadmustafa.polyglotbank.customer.domain.CustomerEventOutbox
import io.github.seadmustafa.polyglotbank.customer.domain.CustomerRepository
import io.github.seadmustafa.polyglotbank.customer.domain.DocumentType
import io.github.seadmustafa.polyglotbank.customer.domain.Identity
import io.github.seadmustafa.polyglotbank.customer.domain.KycStatus
import io.github.seadmustafa.polyglotbank.customer.domain.KycSubmission
import io.github.seadmustafa.polyglotbank.customer.domain.RejectionReason
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** Use-case tests against in-memory adapters: no Spring, no database, milliseconds to run. */
class CustomerServiceTest {
    private class InMemoryCustomers : CustomerRepository {
        val rows = mutableMapOf<String, Customer>()
        var failNextUpdate = false

        override fun findBySubject(subject: String) = rows[subject]

        override fun findById(id: java.util.UUID) = rows.values.firstOrNull { it.id == id }

        override fun insertIfAbsent(customer: Customer): Boolean = rows.putIfAbsent(customer.subject, customer) == null

        override fun update(customer: Customer): Boolean {
            if (failNextUpdate) return false
            val stored = rows[customer.subject] ?: return false
            if (stored.version != customer.version) return false
            rows[customer.subject] = customer.copy(version = customer.version + 1)
            return true
        }
    }

    private class RecordingOutbox : CustomerEventOutbox {
        val events = mutableListOf<CustomerEvent>()

        override fun append(events: List<CustomerEvent>) {
            this.events += events
        }
    }

    private val customers = InMemoryCustomers()
    private val outbox = RecordingOutbox()
    private val clock = Clock.fixed(Instant.parse("2026-12-12T10:00:00Z"), ZoneOffset.UTC)
    private val service = CustomerService(customers, outbox, StubKycVerifier(), clock)
    private val ada = Identity("sub-ada", "ada@example.com", "Ada")

    private fun submission(documentId: UUID = UUID.randomUUID()) =
        KycSubmission(
            DocumentType.PASSPORT,
            documentId,
            UUID.randomUUID(),
        )

    @Test
    fun `first visit registers once, later visits read`() {
        val first = service.getOrRegister(ada)
        val second = service.getOrRegister(ada)

        assertThat(second.id).isEqualTo(first.id)
        assertThat(outbox.events).hasSize(1).first().isInstanceOf(CustomerEvent.CustomerRegistered::class.java)
    }

    @Test
    fun `stub provider approves, and rejects or escalates only the reserved ids`() {
        val approved = service.submitKyc(ada, submission())
        val rejected = service.submitKyc(Identity("sub-bob", null, "Bob"), submission(StubKycVerifier.REJECT_DOCUMENT_ID))
        val escalated = service.submitKyc(Identity("sub-eve", null, "Eve"), submission(StubKycVerifier.ESCALATE_DOCUMENT_ID))

        assertThat(approved.kycStatus).isEqualTo(KycStatus.Approved)
        assertThat(rejected.kycStatus).isEqualTo(KycStatus.Rejected(RejectionReason.SELFIE_MISMATCH))
        assertThat(escalated.kycStatus).isEqualTo(KycStatus.InReview(manualReview = true))
        assertThat(outbox.events.map { it::class.simpleName })
            .containsExactly(
                "CustomerRegistered",
                "KycApproved",
                "CustomerRegistered",
                "KycRejected",
                "CustomerRegistered",
            )
    }

    @Test
    fun `a lost optimistic update is reported, not swallowed`() {
        service.getOrRegister(ada)
        customers.failNextUpdate = true

        assertThatThrownBy { service.submitKyc(ada, submission()) }.isInstanceOf(ConcurrentUpdateException::class.java)
    }
}
