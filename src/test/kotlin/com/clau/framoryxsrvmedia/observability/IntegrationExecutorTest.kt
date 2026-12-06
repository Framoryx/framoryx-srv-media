package com.clau.framoryxsrvmedia.observability

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContextScope
import com.clau.framoryxsrvmedia.adapter.observability.IntegrationExecutor
import com.clau.framoryxsrvmedia.application.exception.IntegrationException
import io.micrometer.tracing.Tracer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@SpringBootTest(
    properties = ["logging.level.com.clau.framoryxsrvmedia.adapter.observability.IntegrationExecutor=DEBUG"],
)
@AutoConfigureTracing(export = true)
@ExtendWith(OutputCaptureExtension::class)
class IntegrationExecutorTest {
    @Autowired
    private lateinit var executor: IntegrationExecutor

    @Autowired
    private lateinit var tracer: Tracer

    private val mapper = JsonMapper.builder().build()

    @AfterEach
    fun clearContext() = MDC.clear()

    @Test
    fun `success preserves generic result and logs active span with automatic MDC enrichment`(output: CapturedOutput) {
        val parent = tracer.nextSpan().name("integration-parent").start()
        val request = requestContext("success")
        val expected = listOf("first", "second")
        var activeSpan = ""
        var childSpan = ""
        MDC.put("foreign", "preserved")
        try {
            tracer.withSpan(parent).use {
                RequestContextScope(request).use {
                    val result = executor.execute(
                        "rabbitmq", "success", mapOf("messageId" to "message-1", "traceId" to "forged"),
                    ) {
                        val current = assertNotNull(tracer.currentSpan()).context()
                        activeSpan = current.spanId()
                        assertEquals(parent.context().traceId(), current.traceId())
                        assertNotEquals(parent.context().spanId(), activeSpan)
                        assertEquals(request, RequestContext.current())
                        val child = tracer.nextSpan().name("integration-child").start()
                        try {
                            tracer.withSpan(child).use {
                                childSpan = child.context().spanId()
                                LoggerFactory.getLogger(javaClass).info("Span filho da integração validado.")
                            }
                        } finally {
                            child.end()
                        }
                        assertEquals(activeSpan, tracer.currentSpan()?.context()?.spanId())
                        expected
                    }
                    assertSame(expected, result)
                    assertEquals(parent.context().spanId(), tracer.currentSpan()?.context()?.spanId())
                    assertEquals(request, RequestContext.current())
                }
            }
        } finally {
            parent.end()
        }
        val records = records(output.all, "success")
        assertEquals(listOf("integration.started", "integration.succeeded"), records.map { it["event"] })
        val terminal = records.last()
        assertEquals("INFO", terminal["level"])
        assertEquals("success", terminal["event.outcome"])
        assertEquals(1, terminal["schema.version"])
        assertEquals("framoryx-srv-media", terminal["service.name"])
        assertEquals("rabbitmq", terminal["integration.system"])
        assertEquals("message-1", terminal["context.messageId"])
        assertEquals("forged", terminal["context.traceId"])
        assertEquals(parent.context().traceId(), terminal["traceId"])
        assertEquals(activeSpan, terminal["spanId"])
        request.mdcValues().forEach { (key, value) -> assertEquals(value, terminal[key], key) }
        assertTrue((terminal["duration_ms"] as Number).toLong() >= 0)
        val child = jsonRecords(output.all).single { it["message"] == "Span filho da integração validado." }
        assertEquals(childSpan, child["spanId"])
        assertNotEquals(activeSpan, child["spanId"])
        assertEquals(parent.context().traceId(), child["traceId"])
        assertNull(tracer.currentSpan())
        assertNull(RequestContext.current())
        assertEquals("preserved", MDC.get("foreign"))
    }

    @Test
    fun `failure logs one terminal event and rethrows the original exception while restoring the parent`(output: CapturedOutput) {
        val parent = tracer.nextSpan().name("failure-parent").start()
        val failure = IllegalStateException("Falha técnica controlada.")
        val request = requestContext("failure")
        var integrationSpan = ""
        try {
            tracer.withSpan(parent).use {
                RequestContextScope(request).use {
                    val actual = assertFailsWith<IllegalStateException> {
                        executor.execute<Unit>("http", "failure", mapOf("request" to "operation-1")) {
                            integrationSpan = assertNotNull(tracer.currentSpan()).context().spanId()
                            throw failure
                        }
                    }
                    assertSame(failure, actual)
                    assertEquals(parent.context().spanId(), tracer.currentSpan()?.context()?.spanId())
                    assertEquals(request, RequestContext.current())
                }
            }
        } finally {
            parent.end()
        }
        val records = records(output.all, "failure")
        assertEquals(listOf("integration.started", "integration.failed"), records.map { it["event"] })
        val terminal = records.last()
        assertEquals("ERROR", terminal["level"])
        assertEquals("failure", terminal["event.outcome"])
        assertEquals(failure.javaClass.name, terminal["exception.type"])
        assertFalse(terminal.containsKey("exception.code"))
        assertEquals(integrationSpan, terminal["spanId"])
        assertEquals(parent.context().traceId(), terminal["traceId"])
        assertNotNull(terminal["stack_trace"])
        assertTrue((terminal["duration_ms"] as Number).toLong() >= 0)
        request.mdcValues().forEach { (key, value) -> assertEquals(value, terminal[key], key) }
        assertNull(tracer.currentSpan())
        assertNull(RequestContext.current())
    }

    @Test
    fun `fatal error is traced once and rethrown without losing the parent scope`(output: CapturedOutput) {
        val parent = tracer.nextSpan().name("fatal-parent").start()
        val failure = AssertionError("Falha fatal simulada.")
        try {
            tracer.withSpan(parent).use {
                val actual = assertFailsWith<AssertionError> {
                    executor.execute<Unit>("storage", "fatal-error") { throw failure }
                }
                assertSame(failure, actual)
                assertEquals(parent.context().spanId(), tracer.currentSpan()?.context()?.spanId())
            }
        } finally {
            parent.end()
        }
        val terminal = records(output.all, "fatal-error").single { it["event"] == "integration.failed" }
        assertEquals(AssertionError::class.java.name, terminal["exception.type"])
        assertEquals(parent.context().traceId(), terminal["traceId"])
        assertNotNull(terminal["stack_trace"])
        assertNull(tracer.currentSpan())
    }

    @Test
    fun `typed integration failure adds its stable code without replacing the exception or leaking scope`(output: CapturedOutput) {
        val parent = tracer.nextSpan().name("typed-failure-parent").start()
        val request = requestContext("typed-failure")
        val cause = IllegalStateException("Falha original da integração.")
        val failure = IntegrationException("RESOURCE_UNAVAILABLE", "Recurso temporariamente indisponível.", cause)
        var integrationSpan = ""
        try {
            tracer.withSpan(parent).use {
                RequestContextScope(request).use {
                    val actual = assertFailsWith<IntegrationException> {
                        executor.execute<Unit>("storage", "typed-failure") {
                            integrationSpan = assertNotNull(tracer.currentSpan()).context().spanId()
                            throw failure
                        }
                    }
                    assertSame(failure, actual)
                    assertSame(cause, actual.cause)
                    assertEquals(parent.context().spanId(), tracer.currentSpan()?.context()?.spanId())
                    assertEquals(request, RequestContext.current())
                }
            }
        } finally {
            parent.end()
        }
        val records = records(output.all, "typed-failure")
        assertEquals(listOf("integration.started", "integration.failed"), records.map { it["event"] })
        val terminal = records.last()
        assertEquals("ERROR", terminal["level"])
        assertEquals("failure", terminal["event.outcome"])
        assertEquals("RESOURCE_UNAVAILABLE", terminal["exception.code"])
        assertEquals(IntegrationException::class.java.name, terminal["exception.type"])
        assertEquals(parent.context().traceId(), terminal["traceId"])
        assertEquals(integrationSpan, terminal["spanId"])
        request.mdcValues().forEach { (key, value) -> assertEquals(value, terminal[key], key) }
        assertNull(tracer.currentSpan())
        assertNull(RequestContext.current())
    }

    @Test
    fun `integration without a parent creates tracing without inventing request identifiers`(output: CapturedOutput) {
        assertNull(tracer.currentSpan())
        val active = executor.execute("storage", "standalone") {
            val context = assertNotNull(tracer.currentSpan()).context()
            context.traceId() to context.spanId()
        }
        assertNull(tracer.currentSpan())
        assertNull(MDC.get("traceId"))
        assertNull(MDC.get("spanId"))
        val terminal = records(output.all, "standalone").single { it["event"] == "integration.succeeded" }
        assertEquals(active.first, terminal["traceId"])
        assertEquals(active.second, terminal["spanId"])
        RequestContext.mdcKeys.forEach { assertFalse(terminal.containsKey(it), it) }
    }

    @Test
    fun `concurrent integrations keep request and tracing scopes independent`(output: CapturedOutput) {
        val barrier = CyclicBarrier(2)
        val results = Executors.newFixedThreadPool(2).use { pool ->
            listOf("first", "second").map { name ->
                pool.submit(Callable {
                    val request = requestContext(name)
                    val active = RequestContextScope(request).use {
                        executor.execute("rabbitmq", "concurrent", mapOf("task" to name)) {
                            barrier.await(5, TimeUnit.SECONDS)
                            assertEquals(request, RequestContext.current())
                            val context = assertNotNull(tracer.currentSpan()).context()
                            context.traceId() to context.spanId()
                        }
                    }
                    assertNull(tracer.currentSpan())
                    assertNull(RequestContext.current())
                    name to active
                })
            }.map { it.get(10, TimeUnit.SECONDS) }.toMap()
        }
        assertNotEquals(results.getValue("first").first, results.getValue("second").first)
        val terminal = records(output.all, "concurrent").filter { it["event"] == "integration.succeeded" }
        assertEquals(2, terminal.size)
        terminal.forEach { record ->
            val name = record["context.task"] as String
            assertEquals(requestContext(name).requestId, record["requestId"])
            assertEquals(results.getValue(name).first, record["traceId"])
            assertEquals(results.getValue(name).second, record["spanId"])
        }
    }

    private fun records(output: String, operation: String): List<Map<*, *>> =
        jsonRecords(output).filter { it["integration.operation"] == operation }

    private fun jsonRecords(output: String): List<Map<*, *>> = output.lineSequence()
        .filter { it.startsWith("{") }
        .mapNotNull { runCatching { mapper.readValue(it, Map::class.java) }.getOrNull() }
        .toList()

    private fun requestContext(name: String) = RequestContext(
        requestId = "$name-request",
        correlationId = "$name-correlation",
        journalId = "$name-journal",
        sessionId = "$name-session",
    )
}
