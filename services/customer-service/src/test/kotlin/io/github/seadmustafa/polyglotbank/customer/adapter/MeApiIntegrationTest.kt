package io.github.seadmustafa.polyglotbank.customer.adapter

import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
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
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer

/** The real HTTP layer, security filters, Flyway schema and SQL against PostgreSQL. */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class MeApiIntegrationTest {
    companion object {
        @Container
        @ServiceConnection
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:18-alpine")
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
