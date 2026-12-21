package io.github.seadmustafa.polyglotbank.customer.adapter.vault

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.client.ExpectedCount.once
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.content
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestClient
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

/** The Vault HTTP conversation, against a scripted Vault. The real one is in MeApiIntegrationTest. */
class VaultTransitCipherTest {
    private val builder = RestClient.builder()
    private val vault = MockRestServiceServer.bindTo(builder).build()

    private fun cipher(
        clock: Clock = Clock.fixed(Instant.parse("2026-12-18T10:00:00Z"), ZoneOffset.UTC),
        roleId: String = "role",
        secretId: String = "secret",
    ) = VaultTransitCipher(builder, clock, "http://vault:8200/", "pii", roleId, secretId)

    private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray())

    private fun expectLogin(token: String) {
        vault
            .expect(once(), requestTo("http://vault:8200/v1/auth/approle/login"))
            .andExpect(method(HttpMethod.POST))
            .andExpect(jsonPath("$.role_id").value("role"))
            .andExpect(jsonPath("$.secret_id").value("secret"))
            .andRespond(
                withSuccess("""{"auth":{"client_token":"$token","lease_duration":3600}}""", MediaType.APPLICATION_JSON),
            )
    }

    @Test
    fun `encrypts and decrypts in one batch per call with the AppRole token`() {
        expectLogin("t-1")
        vault
            .expect(once(), requestTo("http://vault:8200/v1/transit/encrypt/pii"))
            .andExpect(header("X-Vault-Token", "t-1"))
            .andExpect(jsonPath("$.batch_input[0].plaintext").value(b64("Ada Lovelace")))
            .andExpect(jsonPath("$.batch_input[1].plaintext").value(b64("ada@example.com")))
            .andRespond(
                withSuccess(
                    """{"data":{"batch_results":[{"ciphertext":"vault:v1:AAA="},{"ciphertext":"vault:v1:BBB="}]}}""",
                    MediaType.APPLICATION_JSON,
                ),
            )
        vault
            .expect(once(), requestTo("http://vault:8200/v1/transit/decrypt/pii"))
            .andExpect(header("X-Vault-Token", "t-1")) // the token is reused, not fetched again
            .andExpect(content().json("""{"batch_input":[{"ciphertext":"vault:v1:AAA="},{"ciphertext":"vault:v1:BBB="}]}"""))
            .andRespond(
                withSuccess(
                    """{"data":{"batch_results":[{"plaintext":"${b64("Ada Lovelace")}"},{"plaintext":"${b64("ada@example.com")}"}]}}""",
                    MediaType.APPLICATION_JSON,
                ),
            )

        val c = cipher()
        val encrypted = c.encrypt(listOf("Ada Lovelace", "ada@example.com"))
        assertThat(encrypted).containsExactly("vault:v1:AAA=", "vault:v1:BBB=")
        assertThat(c.decrypt(encrypted)).containsExactly("Ada Lovelace", "ada@example.com")
        assertThat(c.encrypt(emptyList())).isEmpty() // no call for nothing
        vault.verify()
    }

    @Test
    fun `signs in again once when Vault refuses the token`() {
        expectLogin("old")
        vault
            .expect(once(), requestTo("http://vault:8200/v1/transit/encrypt/pii"))
            .andExpect(header("X-Vault-Token", "old"))
            .andRespond(withStatus(HttpStatus.FORBIDDEN))
        expectLogin("new")
        vault
            .expect(once(), requestTo("http://vault:8200/v1/transit/encrypt/pii"))
            .andExpect(header("X-Vault-Token", "new"))
            .andRespond(withSuccess("""{"data":{"batch_results":[{"ciphertext":"vault:v1:CCC="}]}}""", MediaType.APPLICATION_JSON))

        assertThat(cipher().encrypt(listOf("x"))).containsExactly("vault:v1:CCC=")
        vault.verify()
    }

    @Test
    fun `fails closed when Vault is down, refuses an item or is not configured`() {
        expectLogin("t")
        vault
            .expect(once(), requestTo("http://vault:8200/v1/transit/decrypt/pii"))
            .andRespond(withSuccess("""{"data":{"batch_results":[{"error":"cipher: message authentication failed"}]}}""", MediaType.APPLICATION_JSON))
        vault
            .expect(once(), requestTo("http://vault:8200/v1/transit/decrypt/pii"))
            .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE))

        val c = cipher()
        assertThatThrownBy { c.decrypt(listOf("vault:v1:tampered=")) }
            .isInstanceOf(PiiCipherUnavailableException::class.java)
            .hasMessageContaining("authentication failed")
        assertThatThrownBy { c.decrypt(listOf("vault:v1:AAA=")) }
            .isInstanceOf(PiiCipherUnavailableException::class.java)
        assertThatThrownBy { cipher(secretId = "").encrypt(listOf("x")) }
            .isInstanceOf(PiiCipherUnavailableException::class.java)
            .hasMessageContaining("not configured")
        vault.verify()
    }

    @Test
    fun `refused AppRole credentials and a token refused twice fail closed`() {
        vault
            .expect(once(), requestTo("http://vault:8200/v1/auth/approle/login"))
            .andRespond(withStatus(HttpStatus.BAD_REQUEST))
        assertThatThrownBy { cipher().encrypt(listOf("x")) }
            .isInstanceOf(PiiCipherUnavailableException::class.java)
            .hasMessageContaining("refused the AppRole credentials")
        vault.verify()
        vault.reset()

        expectLogin("a")
        vault.expect(once(), requestTo("http://vault:8200/v1/transit/encrypt/pii")).andRespond(withStatus(HttpStatus.FORBIDDEN))
        expectLogin("b")
        vault.expect(once(), requestTo("http://vault:8200/v1/transit/encrypt/pii")).andRespond(withStatus(HttpStatus.FORBIDDEN))
        assertThatThrownBy { cipher().encrypt(listOf("x")) }
            .isInstanceOf(PiiCipherUnavailableException::class.java)
            .hasMessageContaining("refused a fresh token")
        vault.verify()
    }

    @Test
    fun `malformed Vault answers fail closed`() {
        vault
            .expect(once(), requestTo("http://vault:8200/v1/auth/approle/login"))
            .andRespond(withSuccess("""{"auth":{}}""", MediaType.APPLICATION_JSON))
        assertThatThrownBy { cipher().encrypt(listOf("x")) }
            .isInstanceOf(PiiCipherUnavailableException::class.java)
            .hasMessageContaining("no client_token")
        vault.verify()
        vault.reset()

        expectLogin("t")
        vault
            .expect(once(), requestTo("http://vault:8200/v1/transit/encrypt/pii"))
            .andRespond(withSuccess("""{"data":{"batch_results":[]}}""", MediaType.APPLICATION_JSON))
        vault
            .expect(once(), requestTo("http://vault:8200/v1/transit/encrypt/pii"))
            .andRespond(withSuccess("""{"data":{"batch_results":[{"ciphertext":""}]}}""", MediaType.APPLICATION_JSON))
        val c = cipher()
        assertThatThrownBy { c.encrypt(listOf("x")) }
            .isInstanceOf(PiiCipherUnavailableException::class.java)
            .hasMessageContaining("no batch results")
        assertThatThrownBy { c.encrypt(listOf("x")) }
            .isInstanceOf(PiiCipherUnavailableException::class.java)
            .hasMessageContaining("no ciphertext")
        assertThat(c.decrypt(emptyList())).isEmpty()
        vault.verify()
    }

    @Test
    fun `recognises only Vault ciphertexts`() {
        val c = cipher()
        assertThat(c.isCiphertext("vault:v1:3JXrQq0ZQe+0lWQh/6kOW0Qy")).isTrue()
        assertThat(c.isCiphertext("vault:v12:AAA=")).isTrue()
        assertThat(c.isCiphertext("ada@example.com")).isFalse()
        assertThat(c.isCiphertext("vault:v1:")).isFalse()
        assertThat(c.isCiphertext("Vault:v1:AAA=")).isFalse()
    }
}
