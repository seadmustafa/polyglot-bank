package io.github.seadmustafa.polyglotbank.customer.adapter

import io.github.seadmustafa.polyglotbank.customer.adapter.persistence.PiiBackfill
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.DefaultApplicationArguments
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import org.testcontainers.utility.MountableFile
import java.util.UUID

/**
 * The real HTTP layer, security filters, Flyway schema and SQL against PostgreSQL, with PII
 * encrypted by a real Vault that the platform's own init script prepared.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class MeApiIntegrationTest {
    companion object {
        private const val ROLE_ID = "customer-service-test-role"
        private const val SECRET_ID = "customer-service-test-secret"

        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18-alpine")

        @Container
        @JvmStatic
        val vault: VaultContainer =
            VaultContainer(DockerImageName.parse("hashicorp/vault:2.2.2"))
                .withCommand("server", "-dev", "-dev-listen-address=0.0.0.0:8200")
                .withEnv("VAULT_DEV_ROOT_TOKEN_ID", "root")
                .withEnv("SKIP_SETCAP", "true")
                .withExposedPorts(8200)
                .withCopyFileToContainer(MountableFile.forHostPath("../../platform/vault/init-transit.sh"), "/init-transit.sh")
                .waitingFor(Wait.forHttp("/v1/sys/health").forStatusCode(200))

        @DynamicPropertySource
        @JvmStatic
        fun vaultProperties(registry: DynamicPropertyRegistry) {
            val init =
                vault.execInContainer(
                    "env",
                    "VAULT_ADDR=http://127.0.0.1:8200",
                    "VAULT_TOKEN=root",
                    "CUSTOMER_VAULT_ROLE_ID=$ROLE_ID",
                    "CUSTOMER_VAULT_SECRET_ID=$SECRET_ID",
                    "sh",
                    "/init-transit.sh",
                )
            check(init.exitCode == 0) { "init-transit.sh failed: ${init.stdout} ${init.stderr}" }
            registry.add("polyglot-bank.pii.vault.address") { "http://${vault.host}:${vault.getMappedPort(8200)}" }
            registry.add("polyglot-bank.pii.vault.role-id") { ROLE_ID }
            registry.add("polyglot-bank.pii.vault.secret-id") { SECRET_ID }
        }
    }

    @Autowired lateinit var mvc: MockMvc

    @Autowired lateinit var jdbc: JdbcClient

    private fun customer(subject: String) =
        jwt()
            .jwt { it.subject(subject).claim("email", "$subject@example.com").claim("name", "Test $subject") }
            .authorities(SimpleGrantedAuthority("ROLE_customer"))

    private fun outboxTypes(subject: String): List<String> =
        jdbc
            .sql(
                "SELECT o.type FROM outbox o JOIN customers c ON o.aggregateid = c.id::text WHERE c.subject = :s ORDER BY o.occurred_at, o.type",
            ).param("s", subject)
            .query(String::class.java)
            .list()
            .filterNotNull()

    @Test
    fun `first call registers the customer and writes the outbox in the same transaction`() {
        mvc
            .perform(get("/v1/me").with(customer("alice")))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.kycStatus").value("AWAITING_DOCUMENTS"))
            .andExpect(jsonPath("$.displayName").value("Test alice"))
            .andExpect(jsonPath("$.email").value("alice@example.com"))

        mvc.perform(get("/v1/me").with(customer("alice"))).andExpect(status().isOk)
        assertThat(outboxTypes("alice")).containsExactly("CustomerRegistered")
    }

    @Test
    fun `outbox events carry the trace of the request that wrote them`() {
        val traceId = "4bf92f3577b34da6a3ce929d0e0e4736"
        mvc
            .perform(get("/v1/me").with(customer("tracy")).header("traceparent", "00-$traceId-00f067aa0ba902b7-01"))
            .andExpect(status().isOk)

        val traceparent =
            jdbc
                .sql("SELECT o.traceparent FROM outbox o JOIN customers c ON o.aggregateid = c.id::text WHERE c.subject = :s")
                .param("s", "tracy")
                .query(String::class.java)
                .single()
        // Same trace, with a span of this service (not the caller's) as the consumer's parent.
        assertThat(traceparent).matches("^00-$traceId-[0-9a-f]{16}-01$").doesNotContain("00f067aa0ba902b7")
    }

    @Test
    fun `kyc approval is stored and published, and cannot be submitted twice`() {
        val body = """{"documentType":"NATIONAL_ID","documentUploadId":"9b2f8c1e-0000-4000-8000-000000000001","selfieUploadId":"9b2f8c1e-0000-4000-8000-000000000002"}"""

        mvc
            .perform(post("/v1/me/kyc").with(customer("bob")).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isAccepted)
            .andExpect(jsonPath("$.kycStatus").value("APPROVED"))
        assertThat(outboxTypes("bob")).containsExactlyInAnyOrder("CustomerRegistered", "KycApproved")

        mvc
            .perform(post("/v1/me/kyc").with(customer("bob")).contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isConflict)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
    }

    @Test
    fun `invalid kyc body is a 400 problem`() {
        mvc
            .perform(
                post("/v1/me/kyc")
                    .with(customer("carol"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"documentType":"DRIVING_LICENCE","documentUploadId":"not-a-uuid"}"""),
            ).andExpect(status().isBadRequest)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
    }

    @Test
    fun `only a service with the customer-contact role can look up contact details`() {
        mvc.perform(get("/v1/me").with(customer("carol"))).andExpect(status().isOk)
        val id =
            jdbc
                .sql("SELECT id::text FROM customers WHERE subject = 'carol'")
                .query(String::class.java)
                .single()
        val notificationService =
            jwt().jwt { it.subject("service-account-pb-notification") }.authorities(SimpleGrantedAuthority("ROLE_customer-contact"))

        mvc
            .perform(get("/internal/v1/customers/$id/contact").with(notificationService))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.email").value("carol@example.com"))
            .andExpect(jsonPath("$.displayName").value("Test carol"))
        mvc
            .perform(get("/internal/v1/customers/00000000-0000-4000-8000-000000000000/contact").with(notificationService))
            .andExpect(status().isNotFound)
        mvc.perform(get("/internal/v1/customers/$id/contact").with(customer("carol"))).andExpect(status().isForbidden)
    }

    @Test
    fun `the database holds only ciphertexts of the email and display name`() {
        mvc
            .perform(get("/v1/me").with(customer("dora")))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.email").value("dora@example.com"))
            .andExpect(jsonPath("$.displayName").value("Test dora"))
        val stored =
            jdbc
                .sql("SELECT email, display_name FROM customers WHERE subject = 'dora'")
                .query { rs, _ -> listOf(rs.getString("email"), rs.getString("display_name")) }
                .single()
        assertThat(stored).allSatisfy { assertThat(it).startsWith("vault:v1:").doesNotContain("dora") }
    }

    @Test
    fun `a customer stored before encryption is encrypted at start-up and still reads the same`(
        @Autowired backfill: PiiBackfill,
    ) {
        val id = UUID.randomUUID()
        jdbc
            .sql(
                """
                INSERT INTO customers (id, subject, email, display_name, kyc_status, created_at, updated_at)
                VALUES (:id, 'legacy-erin', 'erin@example.com', 'Erin Legacy', 'APPROVED', now(), now())
                """.trimIndent(),
            ).param("id", id)
            .update()
        // Readable before the backfill (plaintext passes through) ...
        mvc
            .perform(get("/v1/me").with(customer("legacy-erin")))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.displayName").value("Erin Legacy"))

        backfill.run(DefaultApplicationArguments())

        val stored =
            jdbc
                .sql("SELECT email, display_name FROM customers WHERE id = :id")
                .param("id", id)
                .query { rs, _ -> listOf(rs.getString("email"), rs.getString("display_name")) }
                .single()
        assertThat(stored).allSatisfy { assertThat(it).startsWith("vault:v1:") }
        // ... and after it, decrypted.
        mvc
            .perform(get("/v1/me").with(customer("legacy-erin")))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.email").value("erin@example.com"))
            .andExpect(jsonPath("$.displayName").value("Erin Legacy"))
    }

    @Test
    fun `no token is 401 and a token without the customer role is 403`() {
        mvc.perform(get("/v1/me")).andExpect(status().isUnauthorized)
        mvc.perform(get("/v1/me").with(jwt().jwt { it.subject("mallory") })).andExpect(status().isForbidden)
    }

    @Test
    fun `health is public and errors never leak stack traces`() {
        mvc.perform(get("/actuator/health/liveness")).andExpect(status().isOk)
        mvc
            .perform(get("/v1/me/unknown").with(customer("dave")))
            .andExpect(status().isNotFound)
            .andExpect(content().string(not(containsString("Exception"))))
    }
}

/** A plain container typed for Kotlin (GenericContainer's self type cannot be inferred). */
class VaultContainer(
    image: DockerImageName,
) : GenericContainer<VaultContainer>(image)
