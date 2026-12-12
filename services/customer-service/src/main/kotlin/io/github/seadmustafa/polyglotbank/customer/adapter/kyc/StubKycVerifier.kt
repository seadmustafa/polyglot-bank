package io.github.seadmustafa.polyglotbank.customer.adapter.kyc

import io.github.seadmustafa.polyglotbank.customer.domain.KycDecision
import io.github.seadmustafa.polyglotbank.customer.domain.KycSubmission
import io.github.seadmustafa.polyglotbank.customer.domain.KycVerifier
import io.github.seadmustafa.polyglotbank.customer.domain.RejectionReason
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component

/**
 * A deterministic stand-in for a KYC provider, so every outcome can be exercised in tests and
 * demos. The last hex digit of the document upload id picks the outcome:
 * `e` escalates to manual review, `f` rejects for a selfie mismatch, anything else approves.
 */
@Component
@ConditionalOnProperty(name = ["polyglot-bank.kyc.provider"], havingValue = "stub", matchIfMissing = true)
class StubKycVerifier : KycVerifier {
    override fun verify(submission: KycSubmission): KycDecision =
        when (submission.documentUploadId.toString().last()) {
            'e' -> KycDecision.Escalate
            'f' -> KycDecision.Reject(RejectionReason.SELFIE_MISMATCH)
            else -> KycDecision.Approve
        }
}
