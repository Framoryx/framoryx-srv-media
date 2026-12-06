package com.clau.framoryxsrvmedia.observability

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import com.clau.framoryxsrvmedia.application.exception.DomainException
import io.micrometer.tracing.Tracer
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestComponent
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTracing(export = true)
@Import(TraceabilityTestConfiguration::class)
@ExtendWith(OutputCaptureExtension::class)
class StructuredTraceabilityTest {
    @LocalServerPort
    private var port: Int = 0

    private val mapper = JsonMapper.builder().build()

    @Test
    fun `log JSON captura MDC e acompanha spans filhos mesmo sem amostragem`(output: CapturedOutput) {
        val parentTrace = "1234567890abcdef1234567890abcdef"
        val remoteSpan = "1234567890abcdef"
        val request = HttpRequest.newBuilder(URI("http://localhost:$port/traceability-test?token=segredo-nao-logar"))
            .header("traceparent", "00-$parentTrace-$remoteSpan-00")
            .header("X-Correlation-ID", "correlation-do-header")
            .header("X-Journal-ID", "journal-do-header")
            .header("X-Session-ID", "session-do-header")
            .header("X-Request-ID", "request-forjado")
            .header("X-Trace-ID", "trace-forjado")
            .header("X-Span-ID", "span-forjado")
            .build()
        val response = HttpClient.newHttpClient().use { it.send(request, HttpResponse.BodyHandlers.ofString()) }
        assertEquals(200, response.statusCode())
        val body = mapper.readValue(response.body(), Map::class.java)
        assertEquals(parentTrace, body["traceId"])
        assertNotEquals(remoteSpan, body["spanId"])
        assertNotEquals(body["spanId"], body["childSpanId"])
        assertEquals(body["spanId"], body["restoredSpanId"])
        assertEquals("false", body["sampled"])
        assertNotEquals("request-forjado", body["requestId"])
        assertEquals("correlation-do-header", body["correlationId"])
        assertEquals("journal-do-header", body["journalId"])
        assertEquals("session-do-header", body["sessionId"])
        assertEquals(body["requestId"], response.headers().firstValue("X-Request-ID").orElseThrow())
        assertLog(output.all, "Requisição de rastreabilidade validada", body, body["spanId"])
        assertCompletion(output, body, 200, "/traceability-test")
        assertFalse(output.all.contains("segredo-nao-logar"))
        assertLog(output.all, "Span filho de rastreabilidade validado", body, body["childSpanId"])
        LoggerFactory.getLogger(javaClass).info("Log fora de requisição validado")
        val outside = record(output.all, "Log fora de requisição validado")
        RequestContext.mdcKeys.plus(listOf("traceId", "spanId")).forEach { assertFalse(outside.containsKey(it)) }
    }

    @Test
    fun `async MVC completion preserves request identifiers and emits only one summary`(output: CapturedOutput) {
        val request = HttpRequest.newBuilder(URI("http://localhost:$port/traceability-async-test"))
            .header("X-Correlation-ID", "async-correlation")
            .header("X-Journal-ID", "async-journal")
            .header("X-Session-ID", "async-session")
            .build()
        val response = HttpClient.newHttpClient().use { it.send(request, HttpResponse.BodyHandlers.ofString()) }
        assertEquals(200, response.statusCode())
        val body = mapper.readValue(response.body(), Map::class.java)
        assertEquals("async-correlation", body["correlationId"])
        assertCompletion(output, body, 200, "/traceability-async-test")
    }

    @ParameterizedTest
    @ValueSource(ints = [409, 500])
    fun `handler emits structured error fields and MDC in real JSON`(status: Int, output: CapturedOutput) {
        val request = HttpRequest.newBuilder(URI("http://localhost:$port/traceability-error-test?status=$status"))
            .header("X-Correlation-ID", "error-correlation")
            .header("X-Journal-ID", "error-journal")
            .header("X-Session-ID", "error-session")
            .build()
        val response = HttpClient.newHttpClient().use { it.send(request, HttpResponse.BodyHandlers.ofString()) }
        assertEquals(status, response.statusCode())
        val body = mapper.readValue(response.body(), Map::class.java)
        assertEquals("Mensagem definida pela exceção.", body["message"])
        val log = record(output.all, "Falha no processamento da requisição HTTP.")
        assertEquals("http.request.failed", log["event"])
        assertEquals(status, log["http.status_code"])
        assertEquals("GET", log["http.request.method"])
        assertEquals("/traceability-error-test", log["url.path"])
        assertEquals(DomainException::class.java.name, log["exception.type"])
        assertEquals(if (status == 500) "ERROR" else "WARN", log["level"])
        assertNotNull(log["stack_trace"])
        RequestContext.mdcKeys.plus(listOf("traceId", "spanId")).forEach {
            assertFalse(body.containsKey(it), it)
            assertNotNull(log[it], it)
        }
        assertCompletion(output, log, status, "/traceability-error-test")
        assertEquals("failure", log["event.outcome"])
        assertEquals("error-correlation", log["correlationId"])
        assertEquals("error-journal", log["journalId"])
        assertEquals("error-session", log["sessionId"])
        assertEquals(response.headers().firstValue("X-Request-ID").orElseThrow(), log["requestId"])
    }

    private fun assertCompletion(output: CapturedOutput, context: Map<*, *>, status: Int, path: String) {
        fun records() = output.all.lineSequence().filter { it.startsWith("{") }
            .mapNotNull { runCatching { mapper.readValue(it, Map::class.java) }.getOrNull() }
            .filter { it["event"] == "http.request.completed" && it["url.path"] == path }.toList()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (records().isEmpty() && System.nanoTime() < deadline) Thread.sleep(5)
        val records = records()
        assertEquals(1, records.size)
        val completion = records.single()
        assertEquals(status, completion["http.status_code"])
        assertEquals("GET", completion["http.request.method"])
        assertEquals(if (status < 400) "success" else "failure", completion["event.outcome"])
        assertEquals("framoryx-srv-media", completion["service.name"])
        assertEquals(1, completion["schema.version"])
        assertTrue((completion["duration_ms"] as Number).toLong() >= 0)
        RequestContext.mdcKeys.plus(listOf("traceId", "spanId")).forEach { assertEquals(context[it], completion[it], it) }
        assertFalse(completion.containsKey("stack_trace"))
    }

    private fun assertLog(output: String, message: String, body: Map<*, *>, expectedSpan: Any?) {
        val log = record(output, message)
        RequestContext.mdcKeys.plus("traceId").forEach { assertEquals(body[it], log[it], it) }
        assertEquals(expectedSpan, log["spanId"])
    }

    private fun record(output: String, message: String): Map<*, *> = assertNotNull(
        output.lineSequence().filter { it.startsWith("{") }
            .mapNotNull { runCatching { mapper.readValue(it, Map::class.java) }.getOrNull() }
            .lastOrNull { it["message"] == message },
        "Registro JSON não encontrado: $message",
    )
}

@TestConfiguration(proxyBeanMethods = false)
class TraceabilityTestConfiguration {
    @Bean
    fun traceabilityProbe(tracer: Tracer) = TraceabilityProbe(tracer)
}

@TestComponent
@RestController
class TraceabilityProbe(private val tracer: Tracer) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @GetMapping("/traceability-error-test")
    fun fail(@RequestParam status: Int): Nothing = throw DomainException(status = status, message = "Mensagem definida pela exceção.")

    @GetMapping("/traceability-async-test")
    fun async(): Callable<Map<String, String>> = Callable { inspect() }

    @GetMapping("/traceability-test")
    fun inspect(): Map<String, String> {
        val result = assertNotNull(RequestContext.current()).mdcValues().toMutableMap()
        result["traceId"] = assertNotNull(MDC.get("traceId"))
        result["spanId"] = assertNotNull(MDC.get("spanId"))
        result["sampled"] = tracer.currentSpan()?.context()?.sampled().toString()
        logger.info("Requisição de rastreabilidade validada")
        val child = tracer.nextSpan().name("traceability.child").start()
        try {
            tracer.withSpan(child).use {
                result["childSpanId"] = assertNotNull(MDC.get("spanId"))
                logger.info("Span filho de rastreabilidade validado")
            }
        } finally {
            child.end()
        }
        result["restoredSpanId"] = assertNotNull(MDC.get("spanId"))
        return result
    }
}
