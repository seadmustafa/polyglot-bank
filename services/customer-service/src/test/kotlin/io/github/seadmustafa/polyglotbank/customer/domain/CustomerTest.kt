package io.github.seadmustafa.polyglotbank.customer.domain

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.Instant
import java.util.UUID

class CustomerTest {
    private val now = Instant.parse("2026-12-12T10:00:00Z")
    private val id = UUID.fromString("00000000-0000-0000-0000-000000000001")

    private fun newCustomer() = Customer.register(Identity("sub-1", "ada@example.com", "Ada Lovelace"), id, now).first

    @Test
    fun `registration starts awaiting documents and emits CustomerRegistered`() {
        val (customer, event) = Customer.register(Identity("sub-1", "ada@example.com", "Ada Lovelace"), id, now)

        assertThat(customer.kycStatus).isEqualTo(KycStatus.AwaitingDocuments)
        assertThat(customer.displayName).isEqualTo("Ada Lovelace")
        assertThat(event).isEqualTo(CustomerEvent.CustomerRegistered(id, now))
    }

    @Test
    fun `approval emits KycApproved`() {
        val (approved, events) = newCustomer().submitKyc(KycDecision.Approve, now)

        assertThat(approved.kycStatus).isEqualTo(KycStatus.Approved)
        assertThat(events).containsExactly(CustomerEvent.KycApproved(id, now))
    }

    @Test
    fun `rejection keeps the reason and emits KycRejected`() {
        val (rejected, events) = newCustomer().submitKyc(KycDecision.Reject(RejectionReason.DOCUMENT_EXPIRED), now)

        assertThat(rejected.kycStatus).isEqualTo(KycStatus.Rejected(RejectionReason.DOCUMENT_EXPIRED))
        assertThat(events).containsExactly(CustomerEvent.KycRejected(id, RejectionReason.DOCUMENT_EXPIRED, now))
    }

    @Test
    fun `escalation waits for manual review and emits nothing yet`() {
        val (escalated, events) = newCustomer().submitKyc(KycDecision.Escalate, now)

        assertThat(escalated.kycStatus).isEqualTo(KycStatus.InReview(manualReview = true))
        assertThat(events).isEmpty()
    }

    @Test
    fun `documents can be submitted only once`() {
        val (approved, _) = newCustomer().submitKyc(KycDecision.Approve, now)

        assertThatThrownBy { approved.submitKyc(KycDecision.Approve, now) }
            .isInstanceOf(KycAlreadySubmittedException::class.java)
    }

    @ParameterizedTest
    @CsvSource(
        "'Ada Lovelace', ada@x.io, Ada Lovelace",
        "'<script>alert(1)</script>', ada@x.io, script alert script",
        "'12345', ada.l@x.io, ada.l",
        ", 'çağrı@x.io', çağrı",
        "'', '1234@x.io', Customer",
    )
    fun `display names keep only printable name characters`(
        name: String?,
        email: String?,
        expected: String,
    ) {
        assertThat(Customer.displayNameFrom(Identity("s", email, name))).isEqualTo(expected)
    }
}
