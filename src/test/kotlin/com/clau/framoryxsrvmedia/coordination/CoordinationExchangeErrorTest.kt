package com.clau.framoryxsrvmedia.coordination

import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation.*
import com.clau.framoryxsrvmedia.application.exception.PersistenceException
import com.clau.framoryxsrvmedia.coordination.CoordinationExamples.example
import java.time.Duration
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.dao.DataAccessResourceFailureException
import tools.jackson.databind.node.ObjectNode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CoordinationExchangeErrorTest {
    @ParameterizedTest
    @EnumSource(CoordinationOperation::class)
    fun `missing trusted caller is rejected before parsing and coordination`(operation: CoordinationOperation) {
        val fixture = CoordinationExchangeFixture()
        val response = fixture.execute(operation, byteArrayOf(0xff.toByte()), " ")
        assertProblem(response, 401, "unauthenticated")
        assertTrue(fixture.observer.calls.isEmpty())
    }

    @ParameterizedTest
    @MethodSource("invalidBodies")
    fun `malformed JSON and invalid requests never enter the use case`(operation: CoordinationOperation, body: String) {
        val fixture = CoordinationExchangeFixture()
        assertProblem(fixture.execute(operation, body.toByteArray()), 400, "invalid_request")
        assertEquals(0, fixture.store.acquisitions)
        assertEquals(0, fixture.store.lookups)
        assertTrue(fixture.observer.calls.isEmpty())
    }

    @Test
    fun `unknown job maps to the same problem for snapshot and locked operations`() {
        val fixture = CoordinationExchangeFixture()
        fixture.store.exists = false
        assertProblem(fixture.callExample(LOOKUP, "LookupRequestExample"), 404, "job_not_found")
        assertProblem(fixture.callExample(ACQUIRE, "AcquisitionRequestExample"), 404, "job_not_found")
        assertProblem(fixture.callExample(RENEW, "AttemptIdentityExample"), 404, "job_not_found")
    }

    @Test
    fun `conflicting keys forbidden owners and obsolete leases retain distinct problems`() {
        val fixture = CoordinationExchangeFixture()
        fixture.callExample(ACQUIRE, "AcquisitionRequestExample")
        val otherKey = example("AcquisitionRequestExample").deepCopy() as ObjectNode
        otherKey.put("acquisitionKey", "outra")
        assertProblem(fixture.execute(ACQUIRE, otherKey), 409, "attempt_unavailable")
        assertProblem(fixture.callExample(ACQUIRE, "AcquisitionRequestExample", "outro"), 403, "forbidden")
        assertProblem(fixture.callExample(RENEW, "AttemptIdentityExample", "outro"), 403, "forbidden")

        fixture.store.session.observedAt = fixture.store.session.observedAt.plus(Duration.ofMinutes(2))
        assertProblem(fixture.callExample(ACQUIRE, "AcquisitionRequestExample"), 409, "attempt_obsolete")
        assertProblem(fixture.execute(ACQUIRE, otherKey), 409, "job_not_eligible")
        assertProblem(fixture.callExample(RENEW, "AttemptIdentityExample"), 409, "attempt_obsolete")
    }

    @Test
    fun `a rejected archive or a different result never replaces the accepted result`() {
        val fixture = CoordinationExchangeFixture()
        fixture.callExample(ACQUIRE, "AcquisitionRequestExample")
        val invalid = example("ExtractionResultExample").deepCopy() as ObjectNode
        invalid.put("videoId", "outro")
        assertProblem(fixture.execute(COMPLETE, invalid), 400, "invalid_request")
        assertEquals(0, fixture.store.session.completions)
        assertEquals(200, fixture.callExample(COMPLETE, "ExtractionResultExample").statusCode.value())
        val changed = example("ExtractionResultExample").deepCopy() as ObjectNode
        changed.put("frameCount", 4)
        assertProblem(fixture.execute(COMPLETE, changed), 409, "result_conflict")
        assertEquals(1, fixture.store.session.completions)
    }

    @Test
    fun `different failure reports cannot overwrite the recorded failure`() {
        val fixture = CoordinationExchangeFixture()
        fixture.callExample(ACQUIRE, "AcquisitionRequestExample")
        assertEquals(200, fixture.callExample(FAIL, "FailureRequestExample").statusCode.value())
        val changed = example("FailureRequestExample").deepCopy() as ObjectNode
        (changed.required("failure") as ObjectNode).put("message", "Alterada")
        assertProblem(fixture.execute(FAIL, changed), 409, "failure_conflict")
        assertEquals(1, fixture.store.session.failureReports)
    }

    @ParameterizedTest
    @MethodSource("serviceErrors")
    fun `internal causes stay out of the response`(error: RuntimeException, status: Int, code: String) {
        val fixture = CoordinationExchangeFixture()
        fixture.store.failure = error
        val response = fixture.callExample(LOOKUP, "LookupRequestExample")
        assertProblem(response, status, code)
        assertFalse(response.body.toString().contains("detalhe interno"))
    }

    companion object {
        @JvmStatic
        fun invalidBodies(): List<Arguments> {
            val result = example("ExtractionResultExample").toString()
            return listOf(
                Arguments.of(ACQUIRE, """{"jobId":"job-42","acquisitionKey":" "}"""),
                Arguments.of(ACQUIRE, """{"jobId":"job-42","acquisitionKey":"acq","executorId":"intruso"}"""),
                Arguments.of(LOOKUP, """{"jobId":"job-42","jobId":"job-43"}"""),
                Arguments.of(LOOKUP, """{"JobId":"job-42"}"""),
                Arguments.of(LOOKUP, """{"jobId":"job-42"} {}"""),
                Arguments.of(LOOKUP, """{"jobId":42}"""),
                Arguments.of(LOOKUP, """{"jobId":null}"""),
                Arguments.of(LOOKUP, """["job-42"]"""),
                Arguments.of(LOOKUP, "{"),
                Arguments.of(RENEW, """{"jobId":"job-42"}"""),
                Arguments.of(FAIL, """{"jobId":"job-42","attemptId":"a","failure":{"code":"x","message":""}}"""),
                Arguments.of(FAIL, """{"jobId":"job-42","attemptId":"a","failure":{"code":"x","message":"x","extra":0}}"""),
                Arguments.of(COMPLETE, result.replace("\"frameCount\":3", "\"frameCount\":0")),
                Arguments.of(COMPLETE, result.replace("\"frameCount\":3", "\"frameCount\":\"3\"")),
                Arguments.of(COMPLETE, result.replace("\"frameCount\":3", "\"frameCount\":3.0")),
                Arguments.of(COMPLETE, result.replace("\"frameCount\":3", "\"frameCount\":3e0")),
                Arguments.of(COMPLETE, result.replace("\"frameCount\":3", "\"frameCount\":9223372036854775808")),
                Arguments.of(COMPLETE, result.replace("\"archiveSizeBytes\":120000", "\"archiveSizeBytes\":-1")),
                Arguments.of(COMPLETE, result.replace("\"processingDurationNs\":2000000000", "\"processingDurationNs\":-1")),
                Arguments.of(COMPLETE, result.replace("\"versionId\":\"versao-zip\"", "\"versionId\":null")),
            )
        }

        @JvmStatic
        fun serviceErrors() = listOf(
            Arguments.of(IllegalStateException("detalhe interno"), 500, "internal_error"),
            Arguments.of(PersistenceException("detalhe interno", DataAccessResourceFailureException("detalhe interno")), 503, "coordination_unavailable"),
        )
    }
}
