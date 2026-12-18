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

/**
 * Encrypts personal data before it is stored and decrypts it after it is read, so a copy of the
 * database (a backup, a replica, a leaked dump) holds no readable PII. Values travel in batches:
 * one call per row, not per field.
 */
interface PiiCipher {
    /** Returns one ciphertext per plaintext, in order. */
    fun encrypt(plaintexts: List<String>): List<String>

    /** Returns one plaintext per ciphertext, in order. */
    fun decrypt(ciphertexts: List<String>): List<String>

    /** Whether a stored value is a ciphertext of this cipher (rows written before encryption are not). */
    fun isCiphertext(value: String): Boolean
}
