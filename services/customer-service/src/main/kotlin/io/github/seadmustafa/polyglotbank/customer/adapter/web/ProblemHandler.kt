package io.github.seadmustafa.polyglotbank.customer.adapter.web

import io.github.seadmustafa.polyglotbank.customer.application.ConcurrentUpdateException
import io.github.seadmustafa.polyglotbank.customer.application.CustomerNotFoundException
import io.github.seadmustafa.polyglotbank.customer.domain.KycAlreadySubmittedException
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

/** Maps domain failures to RFC 9457 problems with fixed, non-leaking messages. */
@RestControllerAdvice
class ProblemHandler {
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
