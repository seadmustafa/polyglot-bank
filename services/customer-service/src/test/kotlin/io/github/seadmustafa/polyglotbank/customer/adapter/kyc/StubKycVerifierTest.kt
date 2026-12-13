package io.github.seadmustafa.polyglotbank.customer.adapter.kyc

import io.github.seadmustafa.polyglotbank.customer.domain.DocumentType
import io.github.seadmustafa.polyglotbank.customer.domain.KycDecision
import io.github.seadmustafa.polyglotbank.customer.domain.KycSubmission
import io.github.seadmustafa.polyglotbank.customer.domain.RejectionReason
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

class StubKycVerifierTest {

    private val verifier = StubKycVerifier()

    private fun submit(documentId: UUID) = verifier.verify(
        KycSubmission(DocumentType.NATIONAL_ID, documentId, UUID.randomUUID()),
    )

    @Test
    fun `reserved ids pick escalation and rejection`() {
        assertThat(submit(StubKycVerifier.ESCALATE_DOCUMENT_ID)).isEqualTo(KycDecision.Escalate)
        assertThat(submit(StubKycVerifier.REJECT_DOCUMENT_ID))
            .isEqualTo(KycDecision.Reject(RejectionReason.SELFIE_MISMATCH))
    }

    @Test
    fun `ids that only end in e or f are approved`() {
        // Regression: the old rule looked at the last hex digit, so 1 random id in 8 failed.
        assertThat(submit(UUID.fromString("9b2f8c1e-1234-4000-8000-00000000abce"))).isEqualTo(KycDecision.Approve)
        assertThat(submit(UUID.fromString("9b2f8c1e-1234-4000-8000-00000000abcf"))).isEqualTo(KycDecision.Approve)
    }

    @Test
    fun `random upload ids are always approved`() {
        repeat(10_000) {
            assertThat(submit(UUID.randomUUID())).isEqualTo(KycDecision.Approve)
        }
    }
}
