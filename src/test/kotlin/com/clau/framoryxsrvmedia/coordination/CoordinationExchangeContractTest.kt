package com.clau.framoryxsrvmedia.coordination

import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation.*
import com.clau.framoryxsrvmedia.application.coordination.RecoveryPolicy
import com.clau.framoryxsrvmedia.coordination.CoordinationExamples.example
import com.clau.framoryxsrvmedia.coordination.CoordinationExamples.json
import com.clau.framoryxsrvmedia.domain.enums.ExtractionMode
import com.clau.framoryxsrvmedia.domain.enums.ImageFormat
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionOptions
import com.clau.framoryxsrvmedia.domain.valueobject.VideoSegment
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.node.ObjectNode
import kotlin.test.assertEquals

class CoordinationExchangeContractTest {
    @Test
    fun `OpenAPI examples match application responses through acquisition renewal and completion`() {
        val fixture = CoordinationExchangeFixture()
        assertSuccess(fixture.callExample(LOOKUP, "LookupRequestExample"), example("UnassignedExecutionExample"))
        assertSuccess(fixture.callExample(ACQUIRE, "AcquisitionRequestExample"), example("ActiveAssignmentExample"))
        assertSuccess(fixture.callExample(LOOKUP, "LookupRequestExample"), example("ActiveExecutionExample"))

        fixture.store.session.observedAt = Instant.parse("2026-11-30T12:00:00Z")
        assertSuccess(fixture.callExample(RENEW, "AttemptIdentityExample"), example("RenewedExecutionExample"))

        fixture.store.session.observedAt = Instant.parse("2026-11-30T12:00:30Z")
        val completed = example("CompletedExecutionExample")
        assertSuccess(fixture.callExample(COMPLETE, "ExtractionResultExample"), completed)
        fixture.store.session.observedAt = Instant.parse("2026-11-30T13:00:00Z")
        assertSuccess(fixture.callExample(COMPLETE, "ExtractionResultExample"), completed)
        assertSuccess(fixture.callExample(LOOKUP, "LookupRequestExample"), completed)
        assertSuccess(fixture.callExample(ACQUIRE, "AcquisitionRequestExample"), completed)
        assertEquals(1, fixture.store.session.completions)
    }

    @Test
    fun `all frames assignment preserves large segment boundaries and omits unspecified versions`() {
        val fixture = CoordinationExchangeFixture(
            jobId = "job-43", attemptId = "attempt-1", sourceVersion = null,
            now = Instant.parse("2026-11-30T12:03:00Z"),
            options = ExtractionOptions(
                ExtractionMode.ALL_FRAMES,
                listOf(VideoSegment(Duration.ofSeconds(5), Duration.ofNanos(9007199254740993))),
                ImageFormat.JPEG,
            ),
        )
        val response = fixture.execute(ACQUIRE, """{"jobId":"job-43","acquisitionKey":"acq-1"}""".toByteArray())
        assertSuccess(response, example("ActiveAssignmentAllFramesExample"))
    }

    @ParameterizedTest
    @ValueSource(longs = [0L, 9_007_199_254_740_993L, Long.MAX_VALUE])
    fun `integer result fields preserve precision through JSON parsing and encoding`(durationNanos: Long) {
        val fixture = CoordinationExchangeFixture(jobId = "job-44", videoId = "video-8", attemptId = "attempt-2")
        assertEquals(200, fixture.execute(ACQUIRE, """{"jobId":"job-44","acquisitionKey":"acq-1"}""".toByteArray()).statusCode.value())
        val input = example("ExtractionResultLargeIntegersExample").deepCopy() as ObjectNode
        input.put("processingDurationNs", durationNanos)
        val expected = json.createObjectNode()
        expected.put("kind", "completed")
        expected.set("result", input)
        expected.put("completedAt", fixture.store.session.observedAt.toString())
        assertSuccess(fixture.execute(COMPLETE, input), expected)
        assertEquals(Duration.ofNanos(durationNanos), fixture.store.session.completion?.result?.processingDuration)
    }

    @Test
    fun `failure echoes the original message and preserves the first recording time on replay`() {
        val fixture = CoordinationExchangeFixture()
        fixture.callExample(ACQUIRE, "AcquisitionRequestExample")
        fixture.store.session.observedAt = Instant.parse("2026-11-30T12:00:45Z")
        assertSuccess(fixture.callExample(FAIL, "FailureRequestExample"), example("RecordedFailureExample"))
        fixture.store.session.observedAt = Instant.parse("2026-11-30T13:00:00Z")
        assertSuccess(fixture.callExample(FAIL, "FailureRequestExample"), example("RecordedFailureExample"))
        assertSuccess(fixture.callExample(LOOKUP, "LookupRequestExample"), example("FailedExecutionExample"))
        assertSuccess(fixture.callExample(ACQUIRE, "AcquisitionRequestExample"), example("FailedExecutionExample"))
        assertSuccess(fixture.execute(ACQUIRE, """{"jobId":"job-42","acquisitionKey":"entrega-nova"}""".toByteArray()), example("FailedExecutionExample"))
        assertEquals(1, fixture.store.session.failureReports)
        assertEquals(1, fixture.store.session.history.size)
    }

    @Test
    fun `exhausted attempts are recorded once and replayed as the documented failed representation`() {
        val fixture = CoordinationExchangeFixture(recovery = RecoveryPolicy.Enabled(1))
        fixture.callExample(ACQUIRE, "AcquisitionRequestExample")
        fixture.store.session.observedAt = Instant.parse("2026-11-30T12:01:00Z")
        val exhausted = example("AttemptsExhaustedExecutionExample")
        assertSuccess(fixture.execute(ACQUIRE, """{"jobId":"job-42","acquisitionKey":"entrega-2"}""".toByteArray()), exhausted)
        fixture.store.session.observedAt = Instant.parse("2026-11-30T13:00:00Z")
        assertSuccess(fixture.execute(ACQUIRE, """{"jobId":"job-42","acquisitionKey":"entrega-3"}""".toByteArray()), exhausted)
        assertSuccess(fixture.callExample(LOOKUP, "LookupRequestExample"), exhausted)
        assertEquals(1, fixture.store.session.exhaustions)
        assertEquals(1, fixture.store.session.history.size)
    }

    @Test
    fun `opaque identities and spaces in failure messages are preserved`() {
        val fixture = CoordinationExchangeFixture(jobId = " job / é ", attemptId = " tentativa ")
        fixture.execute(ACQUIRE, """{"jobId":" job / é ","acquisitionKey":" chave "}""".toByteArray(), " executor ")
        val response = fixture.execute(
            FAIL, """{"jobId":" job / é ","attemptId":" tentativa ","failure":{"code":" falha ","message":" "}}""".toByteArray(),
            " executor ",
        )
        assertEquals(200, response.statusCode.value())
        val reservation = requireNotNull(fixture.store.session.currentReservation)
        assertEquals(" chave ", reservation.acquisitionKey)
        assertEquals(" executor ", reservation.executorId)
        assertEquals(" ", fixture.store.session.failures.getValue(" tentativa ").report.message)
        assertEquals(" falha ", fixture.store.session.failures.getValue(" tentativa ").report.code)
    }
}
