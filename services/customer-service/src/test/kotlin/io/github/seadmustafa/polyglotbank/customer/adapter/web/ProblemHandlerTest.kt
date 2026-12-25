package io.github.seadmustafa.polyglotbank.customer.adapter.web

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus

class ProblemHandlerTest {
    @Test
    fun `an exhausted connection pool is service unavailable`() {
        val problem = ProblemHandler().databaseBusy()

        assertThat(problem.status).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE.value())
        assertThat(problem.detail).isEqualTo("Try again shortly.")
    }
}
