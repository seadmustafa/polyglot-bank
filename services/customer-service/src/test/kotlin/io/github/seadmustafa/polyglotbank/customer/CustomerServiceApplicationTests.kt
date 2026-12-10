package io.github.seadmustafa.polyglotbank.customer

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CustomerServiceApplicationTests(
    @Value("\${local.server.port}") private val port: Int,
) {
    private val http = HttpClient.newHttpClient()

    private fun get(path: String): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder(URI.create("http://localhost:$port$path")).build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    @Test
    fun `liveness and readiness are up`() {
        assertThat(get("/actuator/health/liveness").statusCode()).isEqualTo(200)
        assertThat(get("/actuator/health/readiness").statusCode()).isEqualTo(200)
    }

    @Test
    fun `errors never leak stack traces`() {
        val response = get("/does-not-exist")

        assertThat(response.statusCode()).isEqualTo(404)
        assertThat(response.body()).doesNotContain("trace", "Exception")
    }
}
