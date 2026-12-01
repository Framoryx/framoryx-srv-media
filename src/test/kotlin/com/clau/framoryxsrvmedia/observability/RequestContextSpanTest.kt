package com.clau.framoryxsrvmedia.observability

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContextScope
import com.clau.framoryxsrvmedia.adapter.`in`.filter.ContextRequestFilter
import com.clau.framoryxsrvmedia.adapter.observability.IntegrationExecutor
import com.clau.framoryxsrvmedia.adapter.observability.RequestContextSpanAttributes
import io.micrometer.tracing.Tracer
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SpanProcessor
import io.opentelemetry.sdk.trace.data.SpanData
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.MDC
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.core.task.TaskDecorator
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["management.tracing.sampling.probability=1.0"],
)
@AutoConfigureTracing(export = true)
@Import(TraceabilityTestConfiguration::class, RequestContextSpanTest.CaptureConfiguration::class)
class RequestContextSpanTest {
    @Autowired
    private lateinit var tracer: Tracer

    @Autowired
    private lateinit var executor: IntegrationExecutor

    @Autowired
    private lateinit var capture: CapturedSpans

    @Autowired
    @Qualifier("requestContextTaskDecorator")
    private lateinit var decorator: TaskDecorator

    @LocalServerPort
    private var port: Int = 0

    @AfterEach
    fun clearContext() = MDC.clear()

    @ParameterizedTest
    @ValueSource(ints = [200, 409, 500])
    fun `HTTP server and child spans contain the same local request identifiers`(status: Int) {
        val path = if (status == 200) "/traceability-test" else "/traceability-error-test?status=$status"
        val request = HttpRequest.newBuilder(URI("http://localhost:$port$path"))
            .header("X-Correlation-ID", "http-correlation-$status")
            .header("X-Journal-ID", "http-journal-$status")
            .header("X-Session-ID", "http-session-$status")
            .header("X-Request-ID", "forged-request")
            .build()
        val response = HttpClient.newHttpClient().use { it.send(request, HttpResponse.BodyHandlers.ofString()) }
        assertEquals(status, response.statusCode())
        val requestId = response.headers().firstValue("X-Request-ID").orElseThrow()
        assertNotEquals("forged-request", requestId)
        val expected = RequestContext(requestId, "http-correlation-$status", "http-session-$status", "http-journal-$status")
        val spans = capture.await(if (status == 200) 2 else 1) { it.attributes.get(AttributeKey.stringKey("requestId")) == requestId }
        assertEquals(1, spans.count { it.kind.name == "SERVER" })
        spans.forEach { assertIdentifiers(expected, it) }
        if (status == 200) {
            val server = spans.single { it.kind.name == "SERVER" }
            val child = spans.single { it.name == "traceability.child" }
            assertEquals(server.traceId, child.traceId)
            assertEquals(server.spanId, child.parentSpanId)
        }
        assertNull(RequestContext.current())
    }

    @Test
    fun `integration spans capture identifiers on success and error without arbitrary MDC entries`() {
        for (failing in listOf(false, true)) {
            val context = requestContext("integration-$failing")
            MDC.put("foreign", "not-a-span-attribute")
            val failure = IllegalStateException("Falha controlada no teste de atributos.")
            RequestContextScope(context).use {
                if (failing) {
                    assertFailsWith<IllegalStateException> {
                        executor.execute<Unit>("storage", "span-attributes") { throw failure }
                    }
                } else {
                    executor.execute("storage", "span-attributes") { "result" }
                }
            }
            val span = capture.await(1) { it.attributes.get(AttributeKey.stringKey("requestId")) == context.requestId }.single()
            assertIdentifiers(context, span)
            assertEquals(failing, span.events.any { it.name == "exception" })
            assertNull(RequestContext.current())
            assertNull(tracer.currentSpan())
        }
    }

    @Test
    fun `decorated concurrent tasks retain distinct identifiers and restore reused threads`() {
        val barrier = CyclicBarrier(2)
        Executors.newFixedThreadPool(2).use { pool ->
            val futures = (1..2).map { index ->
                val context = requestContext("async-$index")
                val task = RequestContextScope(context).use {
                    decorator.decorate {
                        executor.execute("http", "async-span-attributes") { barrier.await(5, TimeUnit.SECONDS) }
                    }
                }
                pool.submit(Callable {
                    task.run()
                    assertNull(RequestContext.current())
                    assertNull(tracer.currentSpan())
                })
            }
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
        }
        val spans = capture.await(2) { it.name == "http.async-span-attributes" }
        (1..2).forEach { index ->
            val context = requestContext("async-$index")
            assertIdentifiers(context, spans.single { it.attributes.get(AttributeKey.stringKey("requestId")) == context.requestId })
        }
        assertEquals(2, spans.map { it.traceId }.distinct().size)
    }

    @Test
    fun `missing context and missing active span do not fabricate identifiers or break HTTP`() {
        executor.execute("storage", "without-request") { Unit }
        val span = capture.await(1) { it.name == "storage.without-request" }.single()
        RequestContext.mdcKeys.forEach { assertNull(span.attributes.get(AttributeKey.stringKey(it))) }
        ContextRequestFilter().doFilter(MockHttpServletRequest(), MockHttpServletResponse()) { _, _ ->
            assertNotNull(RequestContext.current())
        }
        RequestContextSpanAttributes.enrich(io.opentelemetry.api.trace.Span.getInvalid())
        assertNull(RequestContext.current())
        assertNull(tracer.currentSpan())
    }

    private fun assertIdentifiers(context: RequestContext, span: SpanData) {
        context.mdcValues().forEach { (key, value) -> assertEquals(value, span.attributes.get(AttributeKey.stringKey(key)), key) }
        listOf("foreign", "traceId", "spanId").forEach { assertFalse(span.attributes.asMap().keys.any { key -> key.key == it }) }
    }

    private fun requestContext(prefix: String) = RequestContext("$prefix-request", "$prefix-correlation", "$prefix-session", "$prefix-journal")

    @TestConfiguration(proxyBeanMethods = false)
    class CaptureConfiguration {
        @Bean
        fun capturedSpans() = CapturedSpans()
    }

    class CapturedSpans : SpanProcessor {
        private val spans = LinkedBlockingQueue<SpanData>()

        override fun onStart(parentContext: Context, span: ReadWriteSpan) = Unit
        override fun isStartRequired() = false
        override fun onEnd(span: ReadableSpan) { spans.add(span.toSpanData()) }
        override fun isEndRequired() = true

        fun await(count: Int, predicate: (SpanData) -> Boolean): List<SpanData> {
            val found = mutableListOf<SpanData>()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (found.size < count) {
                val remaining = deadline - System.nanoTime()
                val span = assertNotNull(spans.poll(remaining.coerceAtLeast(0), TimeUnit.NANOSECONDS), "Span esperado não foi concluído.")
                if (predicate(span)) found.add(span)
            }
            return found
        }
    }
}
