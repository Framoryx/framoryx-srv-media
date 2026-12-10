package com.clau.framoryxsrvmedia.domain

import com.clau.framoryxsrvmedia.domain.exception.DomainValidationException
import com.clau.framoryxsrvmedia.domain.valueobject.FailureReport
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FailureReportTest {
    @Test
    fun `failure identifiers must be nonblank and message must not be empty`() {
        val report = FailureReport("job", "attempt", "processing_failed", "Falha no processamento.")
        for (invalid in listOf("", " ", "\t\n", "\u2003")) {
            assertFailsWith<DomainValidationException> { report.copy(jobId = invalid) }
            assertFailsWith<DomainValidationException> { report.copy(attemptId = invalid) }
            assertFailsWith<DomainValidationException> { report.copy(code = invalid) }
        }
        assertFailsWith<DomainValidationException> { report.copy(message = "") }
        assertEquals(" ", report.copy(message = " ").message)
    }

    @Test
    fun `failure reports preserve opaque identifiers codes and human readable messages`() {
        val value = " / 日本 😀 "
        val report = FailureReport(value, value, value, value)
        assertEquals(listOf(value, value, value, value), listOf(report.jobId, report.attemptId, report.code, report.message))
    }
}
