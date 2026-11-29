package com.clau.framoryxsrvmedia.observability

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContextScope
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class RequestContextScopeTest {
    @AfterEach
    fun clearMdc() = MDC.clear()

    @Test
    fun `nested scopes restore previous context and preserve unrelated MDC`() {
        MDC.put("traceId", "trace-original")
        MDC.put("spanId", "span-original")
        MDC.put("tenant", "tenant-original")
        val outer = context("outer")
        val inner = context("inner")
        RequestContextScope(outer).use {
            assertEquals(outer, RequestContext.current())
            RequestContextScope(inner).use { assertEquals(inner, RequestContext.current()) }
            assertEquals(outer, RequestContext.current())
        }
        assertNull(RequestContext.current())
        assertEquals("trace-original", MDC.get("traceId"))
        assertEquals("span-original", MDC.get("spanId"))
        assertEquals("tenant-original", MDC.get("tenant"))
    }

    @Test
    fun `missing context clears only owned keys and restores partial previous values on failure`() {
        MDC.put("requestId", "previous-request")
        MDC.put("journalId", "previous-journal")
        MDC.put("traceId", "trace-original")
        assertFailsWith<IllegalStateException> {
            RequestContextScope(null).use {
                RequestContext.mdcKeys.forEach { assertNull(MDC.get(it)) }
                assertEquals("trace-original", MDC.get("traceId"))
                error("Falha simulada")
            }
        }
        assertEquals("previous-request", MDC.get("requestId"))
        assertEquals("previous-journal", MDC.get("journalId"))
        assertNull(MDC.get("correlationId"))
        assertNull(MDC.get("sessionId"))
    }

    @Test
    fun `closing twice cannot overwrite a subsequent context`() {
        val scope = RequestContextScope(context("first"))
        scope.close()
        RequestContextScope(context("next")).use {
            scope.close()
            assertEquals(context("next"), RequestContext.current())
        }
        assertNull(RequestContext.current())
    }

    private fun context(prefix: String) = RequestContext(
        requestId = "$prefix-request",
        correlationId = "$prefix-correlation",
        journalId = "$prefix-journal",
        sessionId = "$prefix-session",
    )
}
