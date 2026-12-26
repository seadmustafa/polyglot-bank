package io.github.seadmustafa.polyglotbank.customer.adapter.web

import io.github.seadmustafa.polyglotbank.customer.adapter.vault.PiiCipherUnavailableException
import io.github.seadmustafa.polyglotbank.customer.application.ConcurrentUpdateException
import io.github.seadmustafa.polyglotbank.customer.application.CustomerNotFoundException
import io.github.seadmustafa.polyglotbank.customer.domain.KycAlreadySubmittedException
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.jdbc.CannotGetJdbcConnectionException
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

/** Maps domain failures to RFC 9457 problems with fixed, non-leaking messages. */
@RestControllerAdvice
class ProblemHandler {
    private val log = LoggerFactory.getLogger(ProblemHandler::class.java)

    /** Personal data cannot be read or written without Vault; nothing is stored in the clear instead. */
    @ExceptionHandler(PiiCipherUnavailableException::class)
    fun piiCipherUnavailable(e: PiiCipherUnavailableException): ProblemDetail {
        log.error("PII encryption unavailable: {}", e.message)
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Try again shortly.").apply {
            title = "Service Unavailable"
        }
    }

    /** No database connection came free in time: the service is overloaded or the database is down. */
    @ExceptionHandler(CannotCreateTransactionException::class, CannotGetJdbcConnectionException::class)
    fun databaseBusy(): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Try again shortly.").apply {
            title = "Service Unavailable"
        }

    @ExceptionHandler(KycAlreadySubmittedException::class)
    fun kycAlreadySubmitted(): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "Identity documents were already submitted.").apply {
            title = "Conflict"
        }

    @ExceptionHandler(ConcurrentUpdateException::class)
    fun concurrentUpdate(): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "The profile changed meanwhile; retry the request.").apply {
            title = "Conflict"
        }

    @ExceptionHandler(CustomerNotFoundException::class)
    fun customerNotFound(): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "No such customer.").apply {
            title = "Not Found"
        }
}
