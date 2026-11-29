package com.clau.framoryxsrvmedia.exceptions

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import com.clau.framoryxsrvmedia.adapter.`in`.filter.ContextRequestFilter
import com.clau.framoryxsrvmedia.adapter.`in`.rest.handler.GlobalExceptionHandler
import com.clau.framoryxsrvmedia.application.exception.DomainException
import com.clau.framoryxsrvmedia.application.exception.ExternalDomainException
import com.clau.framoryxsrvmedia.application.exception.ExternalServiceUnavaibleException
import com.clau.framoryxsrvmedia.application.exception.response.ApiExceptionResponse
import io.github.resilience4j.bulkhead.Bulkhead
import io.github.resilience4j.bulkhead.BulkheadFullException
import io.github.resilience4j.circuitbreaker.CallNotPermittedException
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.ratelimiter.RateLimiter
import io.github.resilience4j.ratelimiter.RequestNotPermitted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.slf4j.MDC
import org.springframework.boot.test.context.TestComponent
import org.springframework.core.MethodParameter
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.springframework.validation.BeanPropertyBindingResult
import org.springframework.validation.FieldError
import org.springframework.validation.ObjectError
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.request.ServletWebRequest
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GlobalExceptionHandlerTest {
    private val handler = GlobalExceptionHandler()
    private val mvc = MockMvcBuilders.standaloneSetup(ErrorProbe())
        .setControllerAdvice(handler)
        .addFilters<StandaloneMockMvcBuilder>(ContextRequestFilter())
        .build()
    private val mapper = JsonMapper.builder().build()

    @AfterEach
    fun clearMdc() = MDC.clear()

    @ParameterizedTest
    @CsvSource(
        "domain,422", "domain-custom,409", "external-domain,422", "external-custom,424",
        "unavailable,500", "unavailable-custom,503", "circuit,500", "bulkhead,500",
        "rate-limit,500", "timeout,500", "unexpected,500", "status,409",
    )
    fun `errors preserve HTTP semantics and do not serialize internal exception details`(kind: String, status: Int) {
        val before = System.currentTimeMillis()
        val result = mvc.perform(get("/errors/$kind")
            .header("X-Correlation-ID", "correlation-in")
            .header("X-Journal-ID", "journal-in")
            .header("X-Session-ID", "session-in")
            .header("X-Request-ID", "forged-request"))
            .andReturn().response
        assertEquals(status, result.status)
        val body = mapper.readTree(result.contentAsString)
        assertEquals(status, body["status"].asInt())
        assertTrue(body["timestamp"].asLong() in before..System.currentTimeMillis())
        assertEquals("/errors/$kind", body["path"].asText())
        RequestContext.mdcKeys.plus(listOf("traceId", "spanId")).forEach { assertFalse(body.has(it), it) }
        val requestId = assertNotNull(result.getHeader("X-Request-ID"))
        assertEquals(requestId, UUID.fromString(requestId).toString())
        assertFalse(result.contentAsString.contains("segredo-interno"))
        assertFalse(body.has("exception"))
        assertFalse(body.has("stackTrace"))
        assertFalse(body.has("detailMessage"))
        when (kind) {
            "domain", "domain-custom" -> assertEquals("O vídeo não pode ser processado.", body["message"].asText())
            "external-domain", "external-custom", "unavailable", "unavailable-custom", "timeout", "unexpected", "status" ->
                assertEquals("Mensagem definida na origem.", body["message"].asText())
        }
        assertTrue(body["message"].asText().isNotBlank())
        assertNull(RequestContext.current())
    }

    @Test
    fun `framework failures keep their status and required headers`() {
        val cases = listOf(
            get("/required") to 400,
            get("/required").param("count", "invalido") to 400,
            post("/payload").contentType(MediaType.APPLICATION_JSON).content("{") to 400,
            post("/payload").contentType(MediaType.TEXT_PLAIN).content("texto") to 415,
            post("/required") to 405,
            get("/missing") to 404,
        )
        cases.forEach { (request, status) ->
            val result = mvc.perform(request).andReturn().response
            assertEquals(status, result.status)
            assertEquals(status, mapper.readTree(result.contentAsString)["status"].asInt())
            if (status == 405) assertTrue(result.getHeader("Allow").orEmpty().contains("GET"))
        }
    }

    @Test
    fun `validation preserves messages defined by validators without serializing rejected values`() {
        val parameter = MethodParameter(ErrorProbe::class.java.getMethod("payload", Map::class.java), 0)
        val binding = BeanPropertyBindingResult(mapOf("password" to "segredo-interno"), "payload")
        binding.addError(FieldError("payload", "password", "segredo-interno", false, null, null, "A senha precisa atender ao formato solicitado."))
        binding.addError(ObjectError("payload", "A combinação dos campos não é válida."))
        val request = ServletWebRequest(MockHttpServletRequest("POST", "/payload"))
        val result = assertNotNull(handler.handleException(MethodArgumentNotValidException(parameter, binding), request))
        val body = result.body as ApiExceptionResponse
        assertEquals(400, body.status)
        assertEquals(listOf("password", null), body.subErrors.map { it.field })
        assertEquals(listOf("A senha precisa atender ao formato solicitado.", "A combinação dos campos não é válida."), body.subErrors.map { it.message })
        assertFalse(mapper.writeValueAsString(body).contains("segredo-interno"))
    }

    @Test
    fun `tracing fields come from active MDC without clearing foreign context`() {
        MDC.put("traceId", "1234567890abcdef1234567890abcdef")
        MDC.put("spanId", "1234567890abcdef")
        MDC.put("foreign", "preserved")
        val response = mvc.perform(get("/errors/unexpected")).andReturn().response
        val body = mapper.readTree(response.contentAsString)
        RequestContext.mdcKeys.plus(listOf("traceId", "spanId")).forEach { assertFalse(body.has(it), it) }
        assertEquals("1234567890abcdef1234567890abcdef", MDC.get("traceId"))
        assertEquals("1234567890abcdef", MDC.get("spanId"))
        assertEquals("preserved", MDC.get("foreign"))
        assertNull(RequestContext.current())
    }

    @Test
    fun `missing message is preserved and unexpected error is recorded in servlet attributes`() {
        val request = ServletWebRequest(MockHttpServletRequest())
        val ex = IllegalStateException()
        val response = assertNotNull(handler.handleUnexpectedException(ex, request))
        assertEquals(500, response.statusCode.value())
        assertNull((response.body as ApiExceptionResponse).message)
        assertEquals(ex, request.getAttribute("jakarta.servlet.error.exception", ServletWebRequest.SCOPE_REQUEST))
    }

    @Test
    fun `committed response is not written again`() {
        val response = MockHttpServletResponse().apply { flushBuffer() }
        val request = ServletWebRequest(MockHttpServletRequest(), response)
        assertNull(handler.handleUnexpectedException(IllegalStateException("segredo-interno"), request))
        assertEquals("", response.contentAsString)
    }
}

@TestComponent
@RestController
private class ErrorProbe {
    @GetMapping("/errors/{kind}")
    fun fail(@PathVariable kind: String): String = throw when (kind) {
        "domain" -> DomainException(message = "O vídeo não pode ser processado.")
        "domain-custom" -> DomainException(status = 409, message = "O vídeo não pode ser processado.")
        "external-domain" -> ExternalDomainException(message = "Mensagem definida na origem.")
        "external-custom" -> ExternalDomainException(status = 424, message = "Mensagem definida na origem.")
        "unavailable" -> ExternalServiceUnavaibleException(message = "Mensagem definida na origem.")
        "unavailable-custom" -> ExternalServiceUnavaibleException(status = 503, message = "Mensagem definida na origem.")
        "circuit" -> CallNotPermittedException.createCallNotPermittedException(CircuitBreaker.ofDefaults("test"))
        "bulkhead" -> BulkheadFullException.createBulkheadFullException(Bulkhead.ofDefaults("test"))
        "rate-limit" -> RequestNotPermitted.createRequestNotPermitted(RateLimiter.ofDefaults("test"))
        "timeout" -> TimeoutException("Mensagem definida na origem.")
        "status" -> ResponseStatusException(HttpStatus.CONFLICT, "Mensagem definida na origem.")
        else -> IllegalStateException("Mensagem definida na origem.", RuntimeException("segredo-interno"))
    }

    @GetMapping("/required")
    fun required(@RequestParam count: Int): Int = count

    @PostMapping("/payload", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun payload(@RequestBody payload: Map<String, String>): Map<String, String> = payload
}
