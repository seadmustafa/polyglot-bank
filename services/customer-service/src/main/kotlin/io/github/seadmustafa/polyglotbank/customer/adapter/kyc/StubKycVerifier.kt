package io.github.seadmustafa.polyglotbank.customer.adapter.kyc

import io.github.seadmustafa.polyglotbank.customer.domain.KycDecision
import io.github.seadmustafa.polyglotbank.customer.domain.KycSubmission
import io.github.seadmustafa.polyglotbank.customer.domain.KycVerifier
import io.github.seadmustafa.polyglotbank.customer.domain.RejectionReason
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * A deterministic stand-in for a KYC provider. It approves every submission except two reserved
 * document upload ids, so tests and demos can still reach the other outcomes on purpose:
 * [ESCALATE_DOCUMENT_ID] goes to manual review and [REJECT_DOCUMENT_ID] is rejected for a selfie
 * mismatch.
 *
 * The reserved ids are exact values, not a pattern: a random upload id (the web app sends a
 * random UUID) can never pick a non-approving outcome by accident.
 */
@Component
@ConditionalOnProperty(name = ["polyglot-bank.kyc.provider"], havingValue = "stub", matchIfMissing = true)
class StubKycVerifier : KycVerifier {
    override fun verify(submission: KycSubmission): KycDecision =
        when (submission.documentUploadId) {
            ESCALATE_DOCUMENT_ID -> KycDecision.Escalate
            REJECT_DOCUMENT_ID -> KycDecision.Reject(RejectionReason.SELFIE_MISMATCH)
            else -> KycDecision.Approve
        }

    companion object {
        val ESCALATE_DOCUMENT_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000000e")
        val REJECT_DOCUMENT_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000000f")
    }
}
