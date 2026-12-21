package io.github.seadmustafa.polyglotbank.customer.adapter.vault

import io.github.seadmustafa.polyglotbank.customer.domain.PiiCipher
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import tools.jackson.databind.JsonNode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/**
 * PII encryption with HashiCorp Vault's Transit engine (ADR 18): the key never leaves Vault, and
 * this service may only encrypt and decrypt with it, never read or export it.
 *
 * The service signs in with AppRole (role id and secret id from the environment), keeps the
 * token until a third of its lease is left, and signs in again once if Vault answers 403 (the
 * token was revoked or expired early). Ciphertexts look like `vault:v1:…`; the version names the
 * key version, so a rotated key still decrypts older rows.
 */
@Component
class VaultTransitCipher(
    builder: RestClient.Builder,
    private val clock: Clock,
    @Value("\${polyglot-bank.pii.vault.address}") address: String,
    @Value("\${polyglot-bank.pii.vault.key}") private val key: String,
    @Value("\${polyglot-bank.pii.vault.role-id:}") private val roleId: String,
    @Value("\${polyglot-bank.pii.vault.secret-id:}") private val secretId: String,
) : PiiCipher {
    private val client: RestClient = builder.baseUrl(address.trimEnd('/')).build()

    @Volatile private var token: CachedToken? = null

    override fun encrypt(plaintexts: List<String>): List<String> {
        if (plaintexts.isEmpty()) return emptyList()
        val input = plaintexts.map { mapOf("plaintext" to Base64.getEncoder().encodeToString(it.toByteArray())) }
        return batch("encrypt", input).map { it.text("ciphertext") }
    }

    override fun decrypt(ciphertexts: List<String>): List<String> {
        if (ciphertexts.isEmpty()) return emptyList()
        val input = ciphertexts.map { mapOf("ciphertext" to it) }
        return batch("decrypt", input).map { String(Base64.getDecoder().decode(it.text("plaintext"))) }
    }

    override fun isCiphertext(value: String): Boolean = CIPHERTEXT.matches(value)

    private fun batch(
        operation: String,
        input: List<Map<String, String>>,
    ): List<JsonNode> {
        val body = mapOf("batch_input" to input)
        val path = "/v1/transit/$operation/$key"
        val response =
            post(path, body, signedIn())
                ?: run {
                    // The token was revoked or expired early: sign in again, once.
                    token = null
                    post(path, body, signedIn()) ?: throw PiiCipherUnavailableException("Vault refused a fresh token", null)
                }
        val results = response.get("data")?.get("batch_results")
        if (results == null || !results.isArray || results.size() != input.size) {
            throw PiiCipherUnavailableException("Vault returned no batch results for $operation", null)
        }
        return (0 until results.size()).map { index ->
            val result = results.get(index)
            if (result.hasNonNull("error")) {
                // Vault's message names the failing item's problem, never its plaintext.
                throw PiiCipherUnavailableException("Vault could not $operation: ${result.get("error").asString()}", null)
            }
            result
        }
    }

    /** Vault's answer, or null when Vault refused the token (403). */
    private fun post(
        path: String,
        body: Any,
        vaultToken: String,
    ): JsonNode? =
        try {
            client
                .post()
                .uri(path)
                .header("X-Vault-Token", vaultToken)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(JsonNode::class.java)
                ?: throw PiiCipherUnavailableException("Vault returned an empty answer", null)
        } catch (e: RestClientException) {
            if (e is HttpClientErrorException && e.statusCode.value() == HttpStatus.FORBIDDEN.value()) {
                null
            } else {
                throw PiiCipherUnavailableException("Vault is unavailable", e)
            }
        }

    /** A valid Vault token, signing in with AppRole when there is none or it is near expiry. */
    private fun signedIn(): String {
        token?.takeIf { clock.instant().isBefore(it.refreshAt) }?.let { return it.value }
        synchronized(this) {
            token?.takeIf { clock.instant().isBefore(it.refreshAt) }?.let { return it.value }
            if (roleId.isBlank() || secretId.isBlank()) {
                throw PiiCipherUnavailableException("Vault AppRole credentials are not configured", null)
            }
            val auth =
                try {
                    client
                        .post()
                        .uri("/v1/auth/approle/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(mapOf("role_id" to roleId, "secret_id" to secretId))
                        .retrieve()
                        .body(JsonNode::class.java)
                        ?.get("auth")
                        ?: throw PiiCipherUnavailableException("Vault returned no token", null)
                } catch (e: RestClientException) {
                    throw PiiCipherUnavailableException(
                        if (e is HttpClientErrorException && e.statusCode.value() == HttpStatus.BAD_REQUEST.value()) {
                            "Vault refused the AppRole credentials"
                        } else {
                            "Vault is unavailable"
                        },
                        e,
                    )
                }
            val value = auth.text("client_token")
            val leaseSeconds = if (auth.hasNonNull("lease_duration")) auth.get("lease_duration").asLong() else 0L
            val lease = Duration.ofSeconds(leaseSeconds).coerceAtLeast(Duration.ofSeconds(30))
            val cached = CachedToken(value, clock.instant().plus(lease.multipliedBy(2).dividedBy(3)))
            token = cached
            return cached.value
        }
    }

    private fun JsonNode.text(field: String): String =
        get(field)?.asString()?.takeIf { it.isNotEmpty() }
            ?: throw PiiCipherUnavailableException("Vault returned no $field", null)

    private data class CachedToken(
        val value: String,
        val refreshAt: Instant,
    )

    private companion object {
        val CIPHERTEXT = Regex("^vault:v[0-9]+:[A-Za-z0-9+/=]+$")
    }
}

/** Vault could not be reached or refused the request; nothing was stored or returned. */
class PiiCipherUnavailableException(
    message: String,
    cause: Throwable?,
) : RuntimeException(message, cause)
