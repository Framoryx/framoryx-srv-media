package com.clau.framoryxsrvmedia.observability

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContextScope
import com.clau.framoryxsrvmedia.adapter.observability.DurableDispatchContext
import com.clau.framoryxsrvmedia.application.message.DispatchContext
import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch
import com.clau.framoryxsrvmedia.application.message.OutboxClaim
import com.clau.framoryxsrvmedia.application.message.RelayOutcome
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationRegistry
import io.micrometer.tracing.Tracer
import io.micrometer.tracing.propagation.Propagator
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.context.Context
import io.opentelemetry.api.baggage.Baggage
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

@SpringBootTest(properties = ["management.tracing.sampling.probability=1.0"])
@AutoConfigureTracing(export = true)
@Import(RequestContextSpanTest.CaptureConfiguration::class)
class DurableDispatchContextTest {
    @Autowired private lateinit var tracer: Tracer
    @Autowired private lateinit var propagator: Propagator
    @Autowired private lateinit var observations: ObservationRegistry
    @Autowired private lateinit var meters: MeterRegistry
    @Autowired private lateinit var spans: RequestContextSpanTest.CapturedSpans
    private fun adapter() = DurableDispatchContext(tracer, propagator, observations, meters)

    @Test
    fun `capture requires explicit context and does not fabricate native trace identifiers`() {
        val adapter = adapter()
        assertFailsWith<IllegalStateException> { adapter.capture() }
        val ids = RequestContext("original", "opaque-correlation", "session", "journal")
        RequestContextScope(ids).use {
            assertEquals(DispatchContext(ids.correlationId, ids.journalId, ids.sessionId), adapter.capture())
        }
        assertNull(RequestContext.current())
    }

    @Test
    fun `missing persisted trace starts root and isolates unrelated observation and baggage`() {
        val adapter = adapter()
        val claim = OutboxClaim(ExtractionDispatch(UUID.randomUUID().toString(), "isolated"), DispatchContext("correlation", "journal", "session"), UUID.randomUUID())
        val observation = Observation.start("foreign-observation", observations)
        try {
            observation.openScope().use {
                val previousTrace = assertNotNull(tracer.currentSpan()).context().traceId()
                Baggage.builder().put("private", "foreign-value").build().storeInContext(Context.current()).makeCurrent().use {
                    RequestContextScope(RequestContext("previous", "foreign", "foreign", "foreign")).use {
                        val previous = RequestContext.current()
                        assertEquals(RelayOutcome.PUBLISHED, adapter.run(claim) {
                            assertNotEquals(previousTrace, tracer.currentSpan()?.context()?.traceId())
                            assertNull(observations.currentObservation)
                            assertNull(Baggage.current().getEntryValue("private"))
                            assertEquals(claim.context.correlationId, RequestContext.current()?.correlationId)
                            assertEquals("journal", RequestContext.current()?.journalId)
                            RelayOutcome.PUBLISHED
                        })
                        assertEquals(previous, RequestContext.current())
                        assertEquals(previousTrace, tracer.currentSpan()?.context()?.traceId())
                        assertSame(observation, observations.currentObservation)
                        assertEquals("foreign-value", Baggage.current().getEntryValue("private"))
                    }
                }
            }
        } finally { observation.stop() }
        val span = spans.await(1) { it.name == "outbox.publish" && it.attributes.get(AttributeKey.stringKey("messageId")) == claim.dispatch.messageId }.single()
        assertEquals("0".repeat(16), span.parentSpanId)
        assertEquals("published", span.attributes.get(AttributeKey.stringKey("outbox.outcome")))
        assertNull(RequestContext.current())
        assertNull(tracer.currentSpan())
    }

    @Test
    fun `failure ends traced attempt and restores caller identifiers`() {
        val adapter = adapter()
        val claim = OutboxClaim(ExtractionDispatch(UUID.randomUUID().toString(), "failed"), DispatchContext("correlation", "journal", "session"), UUID.randomUUID())
        val failure = IllegalStateException("Falha controlada.")
        assertSame(failure, assertFailsWith<IllegalStateException> { adapter.run(claim) { throw failure } })
        val span = spans.await(1) { it.name == "outbox.publish" && it.attributes.get(AttributeKey.stringKey("messageId")) == claim.dispatch.messageId }.single()
        assertEquals(1, span.events.count { it.name == "exception" })
        assertNotNull(meters.find("framoryx.app.outbox.attempt").tag("outcome", "error").timer())
        assertNull(RequestContext.current())
        assertNull(tracer.currentSpan())
    }
}
