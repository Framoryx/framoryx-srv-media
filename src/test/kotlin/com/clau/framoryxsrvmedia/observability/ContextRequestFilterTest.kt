package com.clau.framoryxsrvmedia.observability

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import com.clau.framoryxsrvmedia.adapter.`in`.filter.ContextRequestFilter
import jakarta.servlet.DispatcherType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ContextRequestFilterTest {
    private val filter = ContextRequestFilter()

    @AfterEach
    fun clearContext() = MDC.clear()

    @Test
    fun `captura apenas tres headers e gera request id local`() {
        val request = MockHttpServletRequest()
        request.addHeader("X-Correlation-ID", "correlation-existente")
        request.addHeader("X-Journal-ID", "journal-existente")
        request.addHeader("X-Session-ID", "session-existente")
        request.addHeader("X-Request-ID", "request-forjado")
        request.addHeader("X-Trace-ID", "trace-forjado")
        request.addHeader("X-Span-ID", "span-forjado")
        val response = MockHttpServletResponse()
        MDC.put("traceId", "trace-do-bridge")
        MDC.put("spanId", "span-do-bridge")
        filter.doFilter(request, response) { _, _ ->
            val context = assertNotNull(RequestContext.current())
            assertEquals("correlation-existente", context.correlationId)
            assertEquals("journal-existente", context.journalId)
            assertEquals("session-existente", context.sessionId)
            UUID.fromString(context.requestId)
            assertNotEquals("request-forjado", context.requestId)
            assertEquals(context.requestId, response.getHeader("X-Request-ID"))
            assertEquals("trace-do-bridge", MDC.get("traceId"))
            assertEquals("span-do-bridge", MDC.get("spanId"))
        }
        assertNull(RequestContext.current())
        assertEquals("trace-do-bridge", MDC.get("traceId"))
    }

    @Test
    fun `headers ausentes brancos duplicados ou com controle recebem novos ids`() {
        val cases = listOf(emptyList(), listOf(" "), listOf("um", "dois"), listOf("linha\nforjada"))
        cases.forEach { values ->
            val request = MockHttpServletRequest()
            listOf("X-Correlation-ID", "X-Journal-ID", "X-Session-ID").forEach { header ->
                values.forEach { request.addHeader(header, it) }
            }
            filter.doFilter(request, MockHttpServletResponse()) { _, _ ->
                assertNotNull(RequestContext.current()).mdcValues().values.forEach(UUID::fromString)
            }
            assertNull(RequestContext.current())
        }
    }

    @Test
    fun `erro restaura somente chaves gerenciadas inclusive contexto anterior parcial`() {
        MDC.put("correlationId", "anterior")
        MDC.put("foreign", "preservado")
        val before = MDC.getCopyOfContextMap()
        assertFailsWith<IllegalStateException> {
            filter.doFilter(MockHttpServletRequest(), MockHttpServletResponse()) { _, _ ->
                assertNotNull(RequestContext.current())
                throw IllegalStateException("Falha simulada")
            }
        }
        assertEquals(before, MDC.getCopyOfContextMap())
    }

    @Test
    fun `dispatch async e erro reutilizam contexto da mesma requisicao`() {
        val request = MockHttpServletRequest()
        val contexts = mutableListOf<RequestContext>()
        listOf(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR).forEach { dispatcher ->
            request.dispatcherType = dispatcher
            filter.doFilter(request, MockHttpServletResponse()) { _, _ -> contexts += assertNotNull(RequestContext.current()) }
            assertNull(RequestContext.current())
        }
        assertEquals(3, contexts.size)
        assertEquals(1, contexts.distinct().size)
    }

    @Test
    fun `requisicoes concorrentes nao compartilham MDC`() {
        val barrier = CyclicBarrier(2)
        Executors.newFixedThreadPool(2).use { pool ->
            val futures = (1..2).map { index ->
                pool.submit<String> {
                    val request = MockHttpServletRequest()
                    request.addHeader("X-Correlation-ID", "correlation-$index")
                    var requestId = ""
                    filter.doFilter(request, MockHttpServletResponse()) { _, _ ->
                        barrier.await(5, TimeUnit.SECONDS)
                        val context = assertNotNull(RequestContext.current())
                        assertEquals("correlation-$index", context.correlationId)
                        requestId = context.requestId
                    }
                    assertNull(RequestContext.current())
                    requestId
                }
            }
            assertEquals(2, futures.map { it.get(10, TimeUnit.SECONDS) }.distinct().size)
        }
    }
}
