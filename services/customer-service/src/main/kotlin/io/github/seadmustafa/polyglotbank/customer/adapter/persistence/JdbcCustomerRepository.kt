package io.github.seadmustafa.polyglotbank.customer.adapter.persistence

import io.github.seadmustafa.polyglotbank.customer.domain.Customer
import io.github.seadmustafa.polyglotbank.customer.domain.CustomerRepository
import io.github.seadmustafa.polyglotbank.customer.domain.KycStatus
import io.github.seadmustafa.polyglotbank.customer.domain.PiiCipher
import io.github.seadmustafa.polyglotbank.customer.domain.RejectionReason
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Plain SQL through JdbcClient: every statement is visible and reviewable.
 *
 * Email and display name are encrypted with [PiiCipher] before they are written and decrypted
 * after they are read; the table only ever holds their ciphertexts (rows from before encryption
 * are encrypted at start-up by [PiiBackfill], and read as they are until then).
 */
@Repository
class JdbcCustomerRepository(
    private val jdbc: JdbcClient,
    private val cipher: PiiCipher,
) : CustomerRepository {
    override fun findBySubject(subject: String): Customer? =
        jdbc
            .sql(
                """
                SELECT id, subject, email, display_name, kyc_status, kyc_manual_review,
                       kyc_rejection_reason, created_at, version
                FROM customers WHERE subject = :subject
                """.trimIndent(),
            ).param("subject", subject)
            .query(RowMapper { rs, _ -> map(rs) })
            .optional()
            .orElse(null)

    override fun findById(id: UUID): Customer? =
        jdbc
            .sql(
                """
                SELECT id, subject, email, display_name, kyc_status, kyc_manual_review,
                       kyc_rejection_reason, created_at, version
                FROM customers WHERE id = :id
                """.trimIndent(),
            ).param("id", id)
            .query(RowMapper { rs, _ -> map(rs) })
            .optional()
            .orElse(null)

    override fun insertIfAbsent(customer: Customer): Boolean {
        val status = KycColumns.of(customer.kycStatus)
        val now = Timestamp.from(customer.createdAt)
        val pii = cipher.encrypt(listOfNotNull(customer.displayName, customer.email))
        val displayName = pii[0]
        val email = if (customer.email == null) null else pii[1]
        return jdbc
            .sql(
                """
                INSERT INTO customers (id, subject, email, display_name, kyc_status, kyc_manual_review,
                                       kyc_rejection_reason, created_at, updated_at, version)
                VALUES (:id, :subject, :email, :displayName, :status, :manual, :reason, :now, :now, 0)
                ON CONFLICT (subject) DO NOTHING
                """.trimIndent(),
            ).param("id", customer.id)
            .param("subject", customer.subject)
            .param("email", email)
            .param("displayName", displayName)
            .param("status", status.status)
            .param("manual", status.manualReview)
            .param("reason", status.rejectionReason)
            .param("now", now)
            .update() == 1
    }

    override fun update(customer: Customer): Boolean {
        val status = KycColumns.of(customer.kycStatus)
        return jdbc
            .sql(
                """
                UPDATE customers
                SET kyc_status = :status, kyc_manual_review = :manual, kyc_rejection_reason = :reason,
                    updated_at = :now, version = version + 1
                WHERE id = :id AND version = :version
                """.trimIndent(),
            ).param("status", status.status)
            .param("manual", status.manualReview)
            .param("reason", status.rejectionReason)
            .param("now", Timestamp.from(Instant.now()))
            .param("id", customer.id)
            .param("version", customer.version)
            .update() == 1
    }

    private fun map(rs: ResultSet): Customer {
        val stored = listOfNotNull(rs.getString("display_name"), rs.getString("email"))
        val plain = reveal(stored)
        return Customer(
            id = rs.getObject("id", UUID::class.java),
            subject = rs.getString("subject"),
            email = plain.getOrNull(1),
            displayName = plain[0],
            kycStatus =
                KycColumns.toStatus(
                    rs.getString("kyc_status"),
                    rs.getBoolean("kyc_manual_review"),
                    rs.getString("kyc_rejection_reason"),
                ),
            createdAt = rs.getTimestamp("created_at").toInstant(),
            version = rs.getLong("version"),
        )
    }

    /** Decrypts the ciphertexts among [values] in one call; legacy plaintext passes through. */
    private fun reveal(values: List<String>): List<String> {
        val encrypted = values.filter(cipher::isCiphertext)
        val decrypted = cipher.decrypt(encrypted).iterator()
        return values.map { if (cipher.isCiphertext(it)) decrypted.next() else it }
    }
}

/** How a KYC status is stored in three columns. */
internal data class KycColumns(
    val status: String,
    val manualReview: Boolean,
    val rejectionReason: String?,
) {
    companion object {
        fun of(status: KycStatus): KycColumns =
            when (status) {
                KycStatus.AwaitingDocuments -> KycColumns("AWAITING_DOCUMENTS", false, null)
                is KycStatus.InReview -> KycColumns("IN_REVIEW", status.manualReview, null)
                KycStatus.Approved -> KycColumns("APPROVED", false, null)
                is KycStatus.Rejected -> KycColumns("REJECTED", false, status.reason.name)
            }

        fun toStatus(
            status: String,
            manualReview: Boolean,
            rejectionReason: String?,
        ): KycStatus =
            when (status) {
                "AWAITING_DOCUMENTS" -> KycStatus.AwaitingDocuments
                "IN_REVIEW" -> KycStatus.InReview(manualReview)
                "APPROVED" -> KycStatus.Approved
                "REJECTED" -> KycStatus.Rejected(RejectionReason.valueOf(requireNotNull(rejectionReason)))
                else -> error("unknown KYC status $status")
            }
    }
}
