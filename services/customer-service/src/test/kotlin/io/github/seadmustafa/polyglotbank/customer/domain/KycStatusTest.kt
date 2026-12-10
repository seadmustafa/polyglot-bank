package io.github.seadmustafa.polyglotbank.customer.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class KycStatusTest {

    @Test
    fun `happy path ends approved and allows accounts`() {
        val approved = KycStatus.AwaitingDocuments.submit().approve()

        assertThat(approved).isEqualTo(KycStatus.Approved)
        assertThat(approved.isTerminal).isTrue()
        assertThat(approved.canOpenAccounts).isTrue()
    }

    @Test
    fun `rejection keeps its reason and blocks accounts`() {
        val rejected = KycStatus.AwaitingDocuments.submit().reject(RejectionReason.SELFIE_MISMATCH)

        assertThat(rejected.reason).isEqualTo(RejectionReason.SELFIE_MISMATCH)
        assertThat(rejected.isTerminal).isTrue()
        assertThat(rejected.canOpenAccounts).isFalse()
    }

    @Test
    fun `escalation moves the case to manual review`() {
        val review = KycStatus.AwaitingDocuments.submit()

        assertThat(review.manualReview).isFalse()
        assertThat(review.escalate().manualReview).isTrue()
        assertThat(review.escalate().isTerminal).isFalse()
    }

    @Test
    fun `non-terminal states cannot open accounts`() {
        listOf(KycStatus.AwaitingDocuments, KycStatus.InReview(manualReview = true)).forEach {
            assertThat(it.isTerminal).isFalse()
            assertThat(it.canOpenAccounts).isFalse()
        }
    }

    @Test
    fun `when over the status is exhaustive without an else branch`() {
        // Adding a new state breaks this function at compile time, which is the point.
        fun label(status: KycStatus): String =
            when (status) {
                KycStatus.AwaitingDocuments -> "awaiting"
                is KycStatus.InReview -> "review"
                KycStatus.Approved -> "approved"
                is KycStatus.Rejected -> "rejected"
            }

        assertThat(label(KycStatus.Approved)).isEqualTo("approved")
        assertThat(label(KycStatus.Rejected(RejectionReason.UNDERAGE))).isEqualTo("rejected")
    }
}
