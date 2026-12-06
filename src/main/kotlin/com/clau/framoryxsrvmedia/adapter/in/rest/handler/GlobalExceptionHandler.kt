package com.clau.framoryxsrvmedia.adapter.`in`.rest.handler

import com.clau.framoryxsrvmedia.application.exception.DomainException
import com.clau.framoryxsrvmedia.application.exception.ExternalDomainException
import com.clau.framoryxsrvmedia.application.exception.ExternalServiceUnavaibleException
import com.clau.framoryxsrvmedia.application.exception.response.ApiExceptionResponse
import com.clau.framoryxsrvmedia.application.exception.response.ApiSubErrorExceptionResponse
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import org.springframework.context.i18n.LocaleContextHolder
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.ErrorResponse
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.context.request.ServletWebRequest
import org.springframework.web.context.request.WebRequest
import org.springframework.web.method.annotation.HandlerMethodValidationException
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler
import org.springframework.web.util.WebUtils

@RestControllerAdvice
class GlobalExceptionHandler : ResponseEntityExceptionHandler() {
    private val log = LoggerFactory.getLogger(GlobalExceptionHandler::class.java)

    @ExceptionHandler(DomainException::class)
    fun handleDomainException(ex: DomainException, request: WebRequest): ResponseEntity<Any>? =
        handleExceptionInternal(ex, null, HttpHeaders(), HttpStatusCode.valueOf(ex.status), request)

    @ExceptionHandler(ExternalDomainException::class)
    fun handleExternalDomainException(ex: ExternalDomainException, request: WebRequest): ResponseEntity<Any>? =
        handleExceptionInternal(ex, null, HttpHeaders(), HttpStatusCode.valueOf(ex.status), request)

    @ExceptionHandler(ExternalServiceUnavaibleException::class)
    fun handleExternalServiceException(ex: ExternalServiceUnavaibleException, request: WebRequest): ResponseEntity<Any>? =
        handleExceptionInternal(ex, null, HttpHeaders(), HttpStatusCode.valueOf(ex.status), request)

    @ExceptionHandler(Exception::class)
    fun handleUnexpectedException(ex: Exception, request: WebRequest): ResponseEntity<Any>? =
        handleExceptionInternal(ex, null, HttpHeaders(), HttpStatus.INTERNAL_SERVER_ERROR, request)

    override fun handleExceptionInternal(
        ex: Exception,
        body: Any?,
        headers: HttpHeaders,
        statusCode: HttpStatusCode,
        request: WebRequest,
    ): ResponseEntity<Any>? {
        if ((request as? ServletWebRequest)?.response?.isCommitted == true) return null

        logException(ex, statusCode, request)

        val details = body ?: (ex as? ErrorResponse)?.updateAndGetBody(messageSource, LocaleContextHolder.getLocale())
        val message = (details as? ProblemDetail)?.detail ?: ex.message
        val response = response(ex, statusCode, message, request)

        if (statusCode.value() == HttpStatus.INTERNAL_SERVER_ERROR.value()) {
            request.setAttribute(WebUtils.ERROR_EXCEPTION_ATTRIBUTE, ex, WebRequest.SCOPE_REQUEST)
        }

        return super.handleExceptionInternal(ex, response, headers, statusCode, request)
    }

    private fun response(
        ex: Exception,
        status: HttpStatusCode,
        message: String?,
        request: WebRequest,
    ): ApiExceptionResponse {
        return ApiExceptionResponse(
            status = status.value(),
            timestamp = System.currentTimeMillis(),
            message = message,
            path = path(request),
            subErrors = subErrors(ex),
        )
    }

    private fun logException(ex: Exception, status: HttpStatusCode, request: WebRequest) {
        log.atLevel(if (status.is5xxServerError) Level.ERROR else Level.WARN)
            .addKeyValue("event", "http.request.failed")
            .addKeyValue("event.outcome", "failure")
            .addKeyValue("http.status_code", status.value())
            .addKeyValue("http.request.method", (request as? ServletWebRequest)?.request?.method)
            .addKeyValue("url.path", path(request))
            .addKeyValue("exception.type", ex.javaClass.name)
            .setCause(ex)
            .log("Falha no processamento da requisição HTTP.")
    }

    private fun path(request: WebRequest): String? = (request as? ServletWebRequest)?.request?.requestURI

    private fun subErrors(ex: Exception): List<ApiSubErrorExceptionResponse> = when (ex) {
        is MethodArgumentNotValidException ->
            ex.bindingResult.fieldErrors.map { ApiSubErrorExceptionResponse(it.field, it.defaultMessage) } +
                ex.bindingResult.globalErrors.map { ApiSubErrorExceptionResponse(null, it.defaultMessage) }
        is HandlerMethodValidationException ->
            ex.parameterValidationResults.flatMap { result ->
                result.resolvableErrors.map {
                    ApiSubErrorExceptionResponse(result.methodParameter.parameterName, it.defaultMessage)
                }
            } + ex.crossParameterValidationResults.map { ApiSubErrorExceptionResponse(null, it.defaultMessage) }
        else -> emptyList()
    }.distinct()
}
