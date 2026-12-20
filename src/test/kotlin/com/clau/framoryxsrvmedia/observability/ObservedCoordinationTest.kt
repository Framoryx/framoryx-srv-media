package com.clau.framoryxsrvmedia.observability

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContextScope
import com.clau.framoryxsrvmedia.adapter.observability.ObservedCoordination
import com.clau.framoryxsrvmedia.application.coordination.AcquisitionOutcome
import com.clau.framoryxsrvmedia.application.coordination.AttemptExhaustion
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOutcomeKind
import com.clau.framoryxsrvmedia.application.coordination.CoordinationRejection
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOutcome
import com.clau.framoryxsrvmedia.application.coordination.TransitionOutcome
import com.clau.framoryxsrvmedia.application.coordination.LookupOutcome
import com.clau.framoryxsrvmedia.domain.DomainFixtures
import com.clau.framoryxsrvmedia.domain.entity.ExecutionCompletion
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import com.clau.framoryxsrvmedia.domain.valueobject.FailureReport
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionResult
import com.clau.framoryxsrvmedia.domain.entity.ExtractionAttempt
import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.tracing.Tracer
import io.opentelemetry.api.common.AttributeKey
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertFailsWith

@SpringBootTest(properties = ["management.tracing.sampling.probability=1.0"])
@AutoConfigureTracing(export = true)
@Import(RequestContextSpanTest.CaptureConfiguration::class)
@ExtendWith(OutputCaptureExtension::class)
class ObservedCoordinationTest {
    @Autowired private lateinit var tracer: Tracer
    @Autowired private lateinit var meters: MeterRegistry
    @Autowired private lateinit var mapper: JsonMapper
    @Autowired private lateinit var spans: RequestContextSpanTest.CapturedSpans

    @Test
    fun `outcomes have one structured terminal log with contextual spans and bounded metric labels`(output: CapturedOutput) {
        val observer = ObservedCoordination(tracer, meters)
        val previousCount = meters.find("framoryx.app.coordination.operation").timers().sumOf { it.count() }
        val reservation = ExecutionReservation(ExtractionAttempt("attempt", DomainFixtures.job.id, DomainFixtures.now),
            "never-log-acquisition", "executor", DomainFixtures.source,
            ObjectReference("never-log-bucket", "never-log-object"), DomainFixtures.now.plusSeconds(30))
        val completion = ExecutionCompletion(ExtractionResult(DomainFixtures.job.id, DomainFixtures.job.videoId,
            reservation.attempt.id, reservation.destination, 1, 10, java.time.Duration.ofNanos(1)), DomainFixtures.now)
        val failure = ExecutionFailure(FailureReport(DomainFixtures.job.id, reservation.attempt.id,
            "never-log-failure-code", "never-log-failure-message"), DomainFixtures.now)
        val outcomes = listOf<CoordinationOutcome>(AcquisitionOutcome.Assigned(DomainFixtures.job, reservation),
            AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_UNAVAILABLE), LookupOutcome.Active("attempt", reservation.leaseExpiresAt),
            LookupOutcome.Unassigned, LookupOutcome.NotFound, AcquisitionOutcome.Completed(completion),
            LookupOutcome.Completed(completion), TransitionOutcome.Renewed(reservation), TransitionOutcome.Completed(completion),
            TransitionOutcome.Failed(failure), TransitionOutcome.Rejected(CoordinationRejection.RESULT_CONFLICT),
            AcquisitionOutcome.Failed(failure), LookupOutcome.Failed(failure))
        for (outcome in outcomes) {
            val jobId = UUID.randomUUID().toString()
            val operation = when (outcome) {
                is AcquisitionOutcome -> CoordinationOperation.ACQUIRE
                is LookupOutcome -> CoordinationOperation.LOOKUP
                is TransitionOutcome.Renewed -> CoordinationOperation.RENEW
                is TransitionOutcome.Completed, is TransitionOutcome.Rejected -> CoordinationOperation.COMPLETE
                is TransitionOutcome.Failed -> CoordinationOperation.FAIL
                else -> error("Resultado sem operação.")
            }
            val context = RequestContext("request-$jobId", "correlation", "session", "journal")
            RequestContextScope(context).use { assertSame(outcome, observer.observe(operation, jobId) { outcome }) }
            val record = records(output.all, jobId).single()
            assertEquals("INFO", record["level"])
            assertEquals(outcome.kind.name.lowercase(), record["event.outcome"])
            assertEquals("coordination.completed", record["event"])
            context.mdcValues().forEach { (key, value) -> assertEquals(value, record[key]) }
            assertNotNull(record["duration_ms"])
            if (outcome is AcquisitionOutcome.Rejected) assertEquals("attempt_unavailable", record["coordination.code"])
            if (outcome is TransitionOutcome.Rejected) assertEquals("result_conflict", record["coordination.code"])
            val expectedAttempt = when (outcome) {
                is AcquisitionOutcome.Assigned, is AcquisitionOutcome.Completed, is LookupOutcome.Active,
                is LookupOutcome.Completed, is TransitionOutcome.Renewed, is TransitionOutcome.Completed,
                is TransitionOutcome.Failed, is AcquisitionOutcome.Failed, is LookupOutcome.Failed -> reservation.attempt.id
                else -> null
            }
            assertEquals(expectedAttempt, record["attemptId"])
            val expectedFailure = if (outcome.kind == CoordinationOutcomeKind.FAILED) "reported" else null
            assertEquals(expectedFailure, record["coordination.failure"])
            assertFalse(record.containsKey("exception.type"))
            val span = spans.await(1) { it.name == "coordination.${operation.name.lowercase()}" && it.attributes.get(AttributeKey.stringKey("jobId")) == jobId }.single()
            assertEquals(span.traceId, record["traceId"])
            assertEquals(span.spanId, record["spanId"])
            context.mdcValues().forEach { (key, value) -> assertEquals(value, span.attributes.get(AttributeKey.stringKey(key))) }
            assertFalse(span.events.any { it.name == "exception" })
            assertEquals(expectedFailure, span.attributes.get(AttributeKey.stringKey("coordination.failure")))
            assertNull(RequestContext.current())
            assertNull(tracer.currentSpan())
        }
        val timers = meters.find("framoryx.app.coordination.operation").timers()
        assertEquals(previousCount + outcomes.size.toLong(), timers.sumOf { it.count() })
        timers.forEach { timer -> assertEquals(setOf("operation", "outcome"), timer.id.tags.map { it.key }.toSet()) }
        listOf("never-log-acquisition", "never-log-bucket", "never-log-object", "never-log-failure-code", "never-log-failure-message").forEach { assertFalse(output.all.contains(it)) }
    }

    @Test
    fun `failed outcomes classify only reserved exhaustion and never expose raw failure content`(output: CapturedOutput) {
        val observer = ObservedCoordination(tracer, meters)
        val exhaustedReport = FailureReport(DomainFixtures.job.id, "exhausted-attempt", AttemptExhaustion.CODE, "never-log-exhaustion-message")
        val reportedReport = FailureReport(DomainFixtures.job.id, "reported-attempt", "Attempts_Exhausted", "never-log-reported-message")
        val cases = listOf(
            Triple(CoordinationOperation.ACQUIRE, AcquisitionOutcome.Failed(ExecutionFailure(exhaustedReport, DomainFixtures.now)), "attempts_exhausted"),
            Triple(CoordinationOperation.LOOKUP, LookupOutcome.Failed(ExecutionFailure(exhaustedReport, DomainFixtures.now)), "attempts_exhausted"),
            Triple(CoordinationOperation.FAIL, TransitionOutcome.Failed(ExecutionFailure(reportedReport, DomainFixtures.now)), "reported"),
            Triple(CoordinationOperation.ACQUIRE, AcquisitionOutcome.Failed(ExecutionFailure(reportedReport, DomainFixtures.now)), "reported"),
        )
        for ((operation, outcome, classification) in cases) {
            val jobId = UUID.randomUUID().toString()
            assertSame(outcome, observer.observe(operation, jobId) { outcome })
            val record = records(output.all, jobId).single()
            val report = when (outcome) {
                is AcquisitionOutcome.Failed -> outcome.failure.report
                is LookupOutcome.Failed -> outcome.failure.report
                is TransitionOutcome.Failed -> outcome.failure.report
                else -> error("Resultado sem falha.")
            }
            assertEquals("failed", record["event.outcome"])
            assertEquals(report.attemptId, record["attemptId"])
            assertEquals(classification, record["coordination.failure"])
            assertNull(record["coordination.code"])
            val span = spans.await(1) { it.attributes.get(AttributeKey.stringKey("jobId")) == jobId }.single()
            assertEquals(classification, span.attributes.get(AttributeKey.stringKey("coordination.failure")))
            assertEquals("failed", span.attributes.get(AttributeKey.stringKey("coordination.outcome")))
            span.attributes.asMap().values.forEach { value ->
                assertFalse(value.toString().contains("never-log") || value.toString() == "Attempts_Exhausted")
            }
        }
        meters.find("framoryx.app.coordination.operation").timers().forEach { timer ->
            assertEquals(setOf("operation", "outcome"), timer.id.tags.map { it.key }.toSet())
            assertFalse(timer.id.tags.any { it.value.contains("attempt") || it.value.contains("never-log") })
        }
        listOf("never-log-exhaustion-message", "never-log-reported-message", "Attempts_Exhausted").forEach { assertFalse(output.all.contains(it)) }
    }

    @Test
    fun `unexpected failures mark the span and log the actual exception while restoring caller context`(output: CapturedOutput) {
        val observer = ObservedCoordination(tracer, meters)
        val jobId = UUID.randomUUID().toString()
        val failure = IllegalStateException("Falha controlada de coordenação.")
        val parent = tracer.nextSpan().name("coordination-caller").start()
        try {
            tracer.withSpan(parent).use {
                assertSame(failure, assertFailsWith<IllegalStateException> {
                    observer.observe<LookupOutcome>(CoordinationOperation.LOOKUP, jobId) { throw failure }
                })
                assertEquals(parent.context().spanId(), tracer.currentSpan()?.context()?.spanId())
            }
        } finally { parent.end() }
        val record = records(output.all, jobId).single()
        assertEquals("ERROR", record["level"])
        assertEquals("coordination.failed", record["event"])
        assertEquals(IllegalStateException::class.java.name, record["exception.type"])
        assertEquals(parent.context().traceId(), record["traceId"])
        assertFalse(record.containsKey("requestId"))
        val span = spans.await(1) { it.attributes.get(AttributeKey.stringKey("jobId")) == jobId }.single()
        assertEquals(parent.context().spanId(), span.parentSpanId)
        assertEquals(1, span.events.count { it.name == "exception" })
        assertEquals(1L, meters.find("framoryx.app.coordination.operation").tag("outcome", "error").timer()!!.count())
        assertNull(tracer.currentSpan())
    }

    private fun records(output: String, jobId: String): List<Map<*, *>> = output.lineSequence().filter { it.startsWith("{") }
        .mapNotNull { runCatching { mapper.readValue(it, Map::class.java) }.getOrNull() }.filter { it["jobId"] == jobId }.toList()
}
