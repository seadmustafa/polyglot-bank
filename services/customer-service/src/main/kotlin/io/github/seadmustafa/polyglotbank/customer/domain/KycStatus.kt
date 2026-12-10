package io.github.seadmustafa.polyglotbank.customer.domain

/**
 * The lifecycle of a customer's identity check.
 *
 * Each state exposes only the transitions that are legal from it, so calling `approve()` on a
 * case that is still waiting for documents does not compile. Terminal states expose none.
 */
sealed interface KycStatus {

    /** Signed up; documents not yet submitted. */
    data object AwaitingDocuments : KycStatus {
        fun submit(): InReview = InReview(manualReview = false)
    }

    /** Documents submitted; the provider (or an analyst, when [manualReview]) is checking them. */
    data class InReview(val manualReview: Boolean) : KycStatus {
        fun approve(): Approved = Approved

        fun reject(reason: RejectionReason): Rejected = Rejected(reason)

        /** The automatic check was inconclusive: hand the case to a person. */
        fun escalate(): InReview = copy(manualReview = true)
    }

    /** Identity confirmed: the customer may open accounts. */
    data object Approved : KycStatus

    /** Identity not confirmed; the reason is kept for the audit trail. */
    data class Rejected(val reason: RejectionReason) : KycStatus

    val isTerminal: Boolean
        get() = this is Approved || this is Rejected

    val canOpenAccounts: Boolean
        get() = this is Approved
}

/** Why a KYC case was rejected. Free text is avoided so no personal data leaks into reasons. */
enum class RejectionReason {
    DOCUMENT_UNREADABLE,
    DOCUMENT_EXPIRED,
    SELFIE_MISMATCH,
    SANCTIONS_HIT,
    UNDERAGE,
}
