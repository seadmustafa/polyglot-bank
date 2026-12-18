package io.github.seadmustafa.polyglotbank.customer.adapter.persistence

import io.github.seadmustafa.polyglotbank.customer.domain.PiiCipher
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Encrypts the email and display name of customers stored before PII encryption (ADR 18), in
 * batches, once per start-up. Each row is updated only if it still holds the plaintext it was
 * read with, so a concurrent change is never overwritten, and running on several replicas at once
 * is harmless. When nothing is left, it is one query.
 */
@Component
class PiiBackfill(
    private val jdbc: JdbcClient,
    private val cipher: PiiCipher,
) : ApplicationRunner {
    private val log = LoggerFactory.getLogger(PiiBackfill::class.java)

    override fun run(args: ApplicationArguments) {
        var total = 0
        var after = UUID(0, 0)
        while (true) {
            // Keyset paging: each row is looked at once per run, even if its update lost a race.
            val rows = plaintextRows(after, BATCH)
            rows.forEach { total += encrypt(it) }
            if (rows.size < BATCH) break
            after = rows.last().id
        }
        if (total > 0) log.info("encrypted the personal data of {} customers stored before encryption", total)
    }

    private fun plaintextRows(
        after: UUID,
        limit: Int,
    ): List<Row> =
        jdbc
            .sql(
                """
                SELECT id, email, display_name FROM customers
                WHERE id > :after
                  AND (display_name NOT LIKE 'vault:v%' OR (email IS NOT NULL AND email NOT LIKE 'vault:v%'))
                ORDER BY id LIMIT :limit
                """.trimIndent(),
            ).param("after", after)
            .param("limit", limit)
            .query { rs, _ -> Row(rs.getObject("id", UUID::class.java), rs.getString("email"), rs.getString("display_name")) }
            .list()

    private fun encrypt(row: Row): Int {
        val displayName = if (cipher.isCiphertext(row.displayName)) row.displayName else cipher.encrypt(listOf(row.displayName))[0]
        val email = row.email?.let { if (cipher.isCiphertext(it)) it else cipher.encrypt(listOf(it))[0] }
        return jdbc
            .sql(
                """
                UPDATE customers SET email = :email, display_name = :displayName
                WHERE id = :id AND display_name = :oldDisplayName
                  AND email IS NOT DISTINCT FROM CAST(:oldEmail AS VARCHAR)
                """.trimIndent(),
            ).param("email", email)
            .param("displayName", displayName)
            .param("id", row.id)
            .param("oldDisplayName", row.displayName)
            .param("oldEmail", row.email)
            .update()
    }

    private data class Row(
        val id: UUID,
        val email: String?,
        val displayName: String,
    )

    private companion object {
        const val BATCH = 100
    }
}
