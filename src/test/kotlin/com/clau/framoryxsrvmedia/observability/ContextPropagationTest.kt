package com.clau.framoryxsrvmedia.observability

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContextScope
import com.clau.framoryxsrvmedia.adapter.observability.BulkheadContextPropagator
import com.sun.net.httpserver.HttpServer
import io.github.resilience4j.bulkhead.ThreadPoolBulkheadRegistry
import io.github.resilience4j.core.ContextPropagator
import io.micrometer.context.ContextSnapshotFactory
import io.micrometer.tracing.Tracer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.task.AsyncTaskExecutor
import org.springframework.core.task.TaskDecorator
import org.springframework.web.client.RestClient
import java.net.InetSocketAddress
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@SpringBootTest(
    properties = [
        "resilience4j.thread-pool-bulkhead.instances.context-propagation.coreThreadPoolSize=1",
        "resilience4j.thread-pool-bulkhead.instances.context-propagation.maxThreadPoolSize=1",
    ],
)
@AutoConfigureTracing(export = true)
class ContextPropagationTest {
    @Autowired
    @Qualifier("requestContextTaskDecorator")
    private lateinit var taskDecorator: TaskDecorator

    @Autowired
    @Qualifier("requestContextSnapshotFactory")
    private lateinit var snapshotFactory: ContextSnapshotFactory

    @Autowired
    @Qualifier("applicationTaskExecutor")
    private lateinit var applicationExecutor: AsyncTaskExecutor

    @Autowired
    private lateinit var bulkheads: ThreadPoolBulkheadRegistry

    @Autowired
    private lateinit var tracer: Tracer

    @Autowired
    @Qualifier("internalRestClient")
    private lateinit var internalClient: RestClient

    @Autowired
    private lateinit var clientBuilder: RestClient.Builder

    @AfterEach
    fun clearContext() {
        MDC.clear()
    }

    @Test
    fun `task decorator restores reused thread after success and failure`() {
        verifyRestoration(taskDecorator::decorate)
    }

    @Test
    fun `bulkhead propagator restores reused thread after success and failure`() {
        val propagator = BulkheadContextPropagator(snapshotFactory)
        verifyRestoration { ContextPropagator.decorateRunnable<Unit>(propagator, it) }
    }

    @Test
    fun `auto configured application executor propagates current context and span`() {
        val request = requestContext("application")
        val span = tracer.nextSpan().name("executor-test").start()
        try {
            tracer.withSpan(span).use {
                RequestContextScope(request).use {
                    val result = applicationExecutor.submit(Callable {
                        RequestContext.current() to tracer.currentSpan()?.context()?.spanId()
                    }).get(5, TimeUnit.SECONDS)
                    assertEquals(request, result.first)
                    assertEquals(span.context().spanId(), result.second)
                }
            }
        } finally {
            span.end()
        }
    }

    @Test
    fun `registry bulkhead inherits propagation and preserves configured limits`() {
        val bulkhead = bulkheads.bulkhead("context-propagation")
        assertEquals(1, bulkhead.bulkheadConfig.coreThreadPoolSize)
        assertEquals(1, bulkhead.bulkheadConfig.maxThreadPoolSize)
        assertEquals(100, bulkhead.bulkheadConfig.queueCapacity)
        val request = requestContext("bulkhead")
        val span = tracer.nextSpan().name("bulkhead-test").start()
        try {
            tracer.withSpan(span).use {
                RequestContextScope(request).use {
                    bulkhead.submit(Callable {
                        assertEquals(request, RequestContext.current())
                        assertEquals(span.context().spanId(), tracer.currentSpan()?.context()?.spanId())
                    }).toCompletableFuture().get(5, TimeUnit.SECONDS)
                    assertFailsWith<ExecutionException> {
                        bulkhead.submit(Callable<Unit> { error("Falha simulada") })
                            .toCompletableFuture().get(5, TimeUnit.SECONDS)
                    }
                }
            }
            bulkhead.submit(Callable {
                assertNull(RequestContext.current())
                assertNull(tracer.currentSpan())
            }).toCompletableFuture().get(5, TimeUnit.SECONDS)
            assertTrue(bulkheads.bulkhead("unconfigured-context").bulkheadConfig.contextPropagator.isNotEmpty())
        } finally {
            span.end()
        }
    }

    @Test
    fun `internal client propagates only custom shared ids and native W3C child span`() {
        withHttpServer { url, headers ->
            val request = requestContext("http")
            val span = tracer.nextSpan().name("http-parent").start()
            try {
                tracer.withSpan(span).use {
                    RequestContextScope(request).use {
                        internalClient.get().uri(url).retrieve().toBodilessEntity()
                    }
                }
                val outgoing = assertNotNull(headers.poll(5, TimeUnit.SECONDS))
                assertEquals(listOf(request.correlationId), outgoing["x-correlation-id"])
                assertEquals(listOf(request.journalId), outgoing["x-journal-id"])
                assertEquals(listOf(request.sessionId), outgoing["x-session-id"])
                assertNull(outgoing["x-request-id"])
                val traceparent = assertNotNull(outgoing["traceparent"]?.single()).split('-')
                assertEquals(span.context().traceId(), traceparent[1])
                assertNotEquals(span.context().spanId(), traceparent[2])
            } finally {
                span.end()
            }
        }
    }

    @Test
    fun `custom shared ids are absent outside request and on unrelated clients`() {
        withHttpServer { url, headers ->
            RequestContextScope(requestContext("private")).use {
                clientBuilder.build().get().uri(url).retrieve().toBodilessEntity()
            }
            assertNoSharedHeaders(assertNotNull(headers.poll(5, TimeUnit.SECONDS)))
            internalClient.get().uri(url).retrieve().toBodilessEntity()
            assertNoSharedHeaders(assertNotNull(headers.poll(5, TimeUnit.SECONDS)))
        }
    }

    private fun verifyRestoration(decorate: (Runnable) -> Runnable) {
        Executors.newSingleThreadExecutor().use { executor ->
            for (fail in listOf(false, true)) {
                val task = capturedTask(decorate, fail)
                executor.submit {
                    val worker = requestContext("worker")
                    val span = tracer.nextSpan().name("worker-original").start()
                    try {
                        tracer.withSpan(span).use {
                            RequestContextScope(worker).use {
                                MDC.put("executorMarker", "preservado")
                                if (fail) assertFailsWith<IllegalStateException> { task.run() } else task.run()
                                assertEquals(worker, RequestContext.current())
                                assertEquals(span.context().spanId(), tracer.currentSpan()?.context()?.spanId())
                                assertEquals(span.context().spanId(), MDC.get("spanId"))
                                assertEquals("preservado", MDC.get("executorMarker"))
                            }
                        }
                    } finally {
                        span.end()
                        MDC.clear()
                    }
                }.get(5, TimeUnit.SECONDS)
                executor.submit(decorate {
                    assertNull(RequestContext.current())
                    assertNull(tracer.currentSpan())
                }).get(5, TimeUnit.SECONDS)
            }
        }
    }

    private fun capturedTask(decorate: (Runnable) -> Runnable, fail: Boolean): Runnable {
        val request = requestContext("caller-$fail")
        val span = tracer.nextSpan().name("caller-original").start()
        return try {
            tracer.withSpan(span).use {
                RequestContextScope(request).use {
                    decorate {
                        assertEquals(request, RequestContext.current())
                        assertEquals(span.context().spanId(), tracer.currentSpan()?.context()?.spanId())
                        assertEquals(span.context().spanId(), MDC.get("spanId"))
                        if (fail) error("Falha simulada")
                    }
                }
            }
        } finally {
            span.end()
        }
    }

    private fun assertNoSharedHeaders(headers: Map<String, List<String>>) {
        for (name in listOf("x-correlation-id", "x-journal-id", "x-session-id", "x-request-id")) {
            assertNull(headers[name])
        }
    }

    private fun withHttpServer(test: (String, LinkedBlockingQueue<Map<String, List<String>>>) -> Unit) {
        val headers = LinkedBlockingQueue<Map<String, List<String>>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            headers.add(exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.toList() })
            exchange.sendResponseHeaders(204, -1)
            exchange.close()
        }
        server.start()
        try {
            test("http://127.0.0.1:${server.address.port}/", headers)
        } finally {
            server.stop(0)
        }
    }

    private fun requestContext(prefix: String) = RequestContext(
        requestId = "$prefix-request",
        correlationId = "$prefix-correlation",
        sessionId = "$prefix-session",
        journalId = "$prefix-journal",
    )
}
