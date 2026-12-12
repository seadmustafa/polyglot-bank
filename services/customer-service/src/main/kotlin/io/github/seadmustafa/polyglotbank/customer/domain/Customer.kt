package io.github.seadmustafa.polyglotbank.customer.domain

import java.time.Instant
import java.util.UUID

/** Who the identity provider says the caller is. */
data class Identity(
    val subject: String,
    val email: String?,
    val name: String?,
)

/**
 * A bank customer. Immutable: every change returns a new instance together with the domain
 * events it caused, which the application layer stores in the outbox in the same transaction.
 */
data class Customer(
    val id: UUID,
    val subject: String,
    val email: String?,
    val displayName: String,
    val kycStatus: KycStatus,
    val createdAt: Instant,
    val version: Long = 0,
) {
    /** Records the provider's verdict on submitted documents. */
    fun submitKyc(decision: KycDecision, now: Instant): Pair<Customer, List<CustomerEvent>> {
        val awaiting =
            kycStatus as? KycStatus.AwaitingDocuments
                ?: throw KycAlreadySubmittedException(kycStatus)
        val review = awaiting.submit()
        return when (decision) {
            KycDecision.Approve -> copy(kycStatus = review.approve()) to listOf(CustomerEvent.KycApproved(id, now))
            is KycDecision.Reject ->
                copy(kycStatus = review.reject(decision.reason)) to listOf(CustomerEvent.KycRejected(id, decision.reason, now))
            KycDecision.Escalate -> copy(kycStatus = review.escalate()) to emptyList()
        }
    }

    companion object {
        private val DISALLOWED = Regex("[^\\p{L}\\p{M} .'-]")
        private val SPACES = Regex("\\s+")

        /** Signs up a new customer from a verified identity. */
        fun register(identity: Identity, id: UUID, now: Instant): Pair<Customer, CustomerEvent> {
            val customer =
                Customer(
                    id = id,
                    subject = identity.subject,
                    email = identity.email?.takeIf { it.length <= 254 },
                    displayName = displayNameFrom(identity),
                    kycStatus = KycStatus.AwaitingDocuments,
                    createdAt = now,
                )
            return customer to CustomerEvent.CustomerRegistered(id, now)
        }

        /** A printable name: letters, marks, spaces and . ' - only, at most 100 characters. */
        fun displayNameFrom(identity: Identity): String {
            val candidates = listOfNotNull(identity.name, identity.email?.substringBefore('@'))
            for (candidate in candidates) {
                val cleaned = candidate.replace(DISALLOWED, " ").replace(SPACES, " ").trim().take(100).trim()
                if (cleaned.any { it.isLetter() }) return cleaned
            }
            return "Customer"
        }
    }
}

/** The KYC provider's verdict. */
sealed interface KycDecision {
    data object Approve : KycDecision

    data class Reject(val reason: RejectionReason) : KycDecision

    /** Inconclusive: a person must look at it. */
    data object Escalate : KycDecision
}

/** The documents a customer submits for verification. */
data class KycSubmission(
    val documentType: DocumentType,
    val documentUploadId: UUID,
    val selfieUploadId: UUID,
)

enum class DocumentType { NATIONAL_ID, PASSPORT }

/** Facts other services react to; written to the outbox. */
sealed interface CustomerEvent {
    val customerId: UUID
    val occurredAt: Instant

    data class CustomerRegistered(override val customerId: UUID, override val occurredAt: Instant) : CustomerEvent

    data class KycApproved(override val customerId: UUID, override val occurredAt: Instant) : CustomerEvent

    data class KycRejected(
        override val customerId: UUID,
        val reason: RejectionReason,
        override val occurredAt: Instant,
    ) : CustomerEvent
}

/** KYC can be submitted once, while documents are awaited. */
class KycAlreadySubmittedException(status: KycStatus) :
    IllegalStateException("KYC was already submitted (status ${status::class.simpleName})")
