package io.github.seadmustafa.polyglotbank.customer.domain

import java.util.UUID

/** Persistence port for customers. */
interface CustomerRepository {
    fun findBySubject(subject: String): Customer?

    fun findById(id: UUID): Customer?

    /** Inserts unless the subject exists; returns true when a row was inserted. */
    fun insertIfAbsent(customer: Customer): Boolean

    /** Optimistic update; returns false when the stored version moved on. */
    fun update(customer: Customer): Boolean
}

/** Outbox port: events written here commit or roll back with the state change. */
interface CustomerEventOutbox {
    fun append(events: List<CustomerEvent>)
}

/** The identity-verification provider. */
fun interface KycVerifier {
    fun verify(submission: KycSubmission): KycDecision
}
