package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.domain.DomainFixtures
import com.clau.framoryxsrvmedia.domain.exception.DomainValidationException
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CoordinationRequestValidationTest {
    @Test
    fun `mutation requests reject blank identifiers without imposing formatting rules`() {
        val request = ExecutionLifecycleFixtures.request
        for (invalid in listOf("", " ", "\t\n", "\u2003")) {
            assertFailsWith<DomainValidationException> { request.copy(jobId = invalid) }
            assertFailsWith<DomainValidationException> { request.copy(attemptId = invalid) }
            assertFailsWith<DomainValidationException> { request.copy(executorId = invalid) }
            assertFailsWith<DomainValidationException> { CompletionRequest(DomainFixtures.result, invalid) }
            assertFailsWith<DomainValidationException> { FailureRequest(ExecutionLifecycleFixtures.report, invalid) }
        }
        val opaque = " / 日本 😀 "
        assertEquals(opaque, AttemptRequest(opaque, opaque, opaque).attemptId)
        assertEquals(opaque, CompletionRequest(DomainFixtures.result, opaque).executorId)
        assertEquals(opaque, FailureRequest(ExecutionLifecycleFixtures.report, opaque).executorId)
    }
}
