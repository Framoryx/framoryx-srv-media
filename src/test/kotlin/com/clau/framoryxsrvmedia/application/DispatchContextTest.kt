package com.clau.framoryxsrvmedia.application

import com.clau.framoryxsrvmedia.application.message.DispatchContext
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DispatchContextTest {
    private val traceparent = "00-${"a".repeat(32)}-${"b".repeat(16)}-01"

    @Test
    fun `opaque identifiers are preserved without trimming or requiring UUID`() {
        val context = DispatchContext(" correlation ", "journal/value", "session:value", traceparent, "vendor=value")
        assertEquals(" correlation ", context.correlationId)
        assertEquals("journal/value", context.journalId)
        assertEquals("session:value", context.sessionId)
        assertEquals(traceparent, context.traceparent)
        assertEquals("vendor=value", context.tracestate)
        assertEquals(null, DispatchContext("c", "j", "s").traceparent)
    }

    @Test
    fun `blank or control identifiers are rejected in every position`() {
        for (invalid in listOf("", " ", "\t", "line\nbreak", "nul\u0000", "delete\u007f", "next\u0085")) {
            assertFailsWith<IllegalArgumentException> { DispatchContext(invalid, "j", "s") }
            assertFailsWith<IllegalArgumentException> { DispatchContext("c", invalid, "s") }
            assertFailsWith<IllegalArgumentException> { DispatchContext("c", "j", invalid) }
        }
    }

    @Test
    fun `malformed or zero W3C parent identifiers are rejected`() {
        for (invalid in listOf("", " ", "invalid", traceparent.uppercase(), traceparent.dropLast(1),
            "00-${"0".repeat(32)}-${"b".repeat(16)}-01", "00-${"a".repeat(32)}-${"0".repeat(16)}-01")) {
            assertFailsWith<IllegalArgumentException> { DispatchContext("c", "j", "s", invalid) }
        }
    }

    @Test
    fun `tracestate requires a parent and printable bounded text`() {
        assertFailsWith<IllegalArgumentException> { DispatchContext("c", "j", "s", tracestate = "vendor=value") }
        for (invalid in listOf("", " ", "\nvalue", "á=value", "a".repeat(513))) {
            assertFailsWith<IllegalArgumentException> { DispatchContext("c", "j", "s", traceparent, invalid) }
        }
    }
}
