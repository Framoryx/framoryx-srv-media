package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.application.usecase.CompleteExtraction
import com.clau.framoryxsrvmedia.application.usecase.FailExtraction
import com.clau.framoryxsrvmedia.application.usecase.RenewExtraction
import com.clau.framoryxsrvmedia.domain.DomainFixtures
import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

class FailExtractionTest {
    private val fixture = ExecutionLifecycleFixtures

    @Test
    fun `failure replay preserves database timestamp and rejects changed reports without another write`() {
        val store = fixture.store()
        store.session.observedAt = DomainFixtures.now.plusSeconds(7)
        val observer = RecordingCoordinationObserver()
        val fail = FailExtraction(store, observer)
        val request = FailureRequest(fixture.report, fixture.request.executorId)
        val first = assertIs<TransitionOutcome.Failed>(fail.fail(request))
        assertEquals(fixture.report, first.failure.report)
        assertEquals(store.session.observedAt, first.failure.recordedAt)
        assertEquals(listOf(CoordinationOperation.FAIL to fixture.request.jobId), observer.calls)
        assertSame(first, observer.outcome)
        store.session.observedAt = fixture.reservation.leaseExpiresAt.plusSeconds(100)
        assertEquals(first, fail.fail(request))
        for (changed in listOf(fixture.report.copy(code = "another_code"), fixture.report.copy(message = "Outra mensagem."))) {
            assertEquals(TransitionOutcome.Rejected(CoordinationRejection.FAILURE_CONFLICT), fail.fail(request.copy(report = changed)))
        }
        for (report in listOf(fixture.report, fixture.report.copy(code = "another_code"))) {
            assertEquals(TransitionOutcome.Rejected(CoordinationRejection.ACQUISITION_OWNER_MISMATCH), fail.fail(FailureRequest(report, "other-executor")))
        }
        assertEquals(1, store.session.failureReports)
        assertEquals(first.failure, store.session.failures[fixture.request.attemptId])
    }

    @Test
    fun `completion and failure are mutually exclusive terminal decisions`() {
        for (completeFirst in listOf(false, true)) {
            val store = fixture.store()
            val complete = CompleteExtraction(store, RecordingCoordinationObserver())
            val fail = FailExtraction(store, RecordingCoordinationObserver())
            val completion = CompletionRequest(DomainFixtures.result, fixture.request.executorId)
            val failure = FailureRequest(fixture.report, fixture.request.executorId)
            if (completeFirst) {
                assertIs<TransitionOutcome.Completed>(complete.complete(completion))
                assertEquals(TransitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE), fail.fail(failure))
            } else {
                assertIs<TransitionOutcome.Failed>(fail.fail(failure))
                assertEquals(TransitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE), complete.complete(completion))
            }
            assertEquals(1, store.session.completions + store.session.failureReports)
        }
    }

    @Test
    fun `all mutations distinguish missing jobs unknown attempts expired leases and owner mismatch`() {
        data class Case(val setup: (CoordinationStoreFake) -> Unit, val request: AttemptRequest, val rejection: CoordinationRejection)
        val cases = listOf(
            Case({ it.exists = false }, fixture.request, CoordinationRejection.JOB_NOT_FOUND),
            Case({}, fixture.request.copy(attemptId = "unknown"), CoordinationRejection.ATTEMPT_OBSOLETE),
            Case({ it.session.observedAt = fixture.reservation.leaseExpiresAt }, fixture.request, CoordinationRejection.ATTEMPT_OBSOLETE),
            Case({ it.session.currentReservation = null }, fixture.request, CoordinationRejection.ATTEMPT_OBSOLETE),
            Case({ it.session.observedAt = fixture.reservation.leaseExpiresAt }, fixture.request.copy(executorId = "other"), CoordinationRejection.ACQUISITION_OWNER_MISMATCH),
        )
        for (operation in listOf(CoordinationOperation.RENEW, CoordinationOperation.COMPLETE, CoordinationOperation.FAIL)) {
            for (case in cases) {
                val store = fixture.store()
                case.setup(store)
                val observer = RecordingCoordinationObserver()
                val outcome = invoke(operation, store, observer, case.request)
                assertEquals(TransitionOutcome.Rejected(case.rejection), outcome, "$operation")
                assertEquals(listOf(operation to case.request.jobId), observer.calls)
                assertSame(outcome, observer.outcome)
                assertEquals(0, store.session.renewals + store.session.completions + store.session.failureReports)
            }
        }
    }

    @Test
    fun `mutation persistence failures propagate through their observed operation`() {
        for (operation in listOf(CoordinationOperation.RENEW, CoordinationOperation.COMPLETE, CoordinationOperation.FAIL)) {
            val store = fixture.store()
            val failure = IllegalStateException("Falha controlada na persistência.")
            store.failure = failure
            val observer = RecordingCoordinationObserver()
            assertSame(failure, assertFailsWith<IllegalStateException> { invoke(operation, store, observer, fixture.request) })
            assertSame(failure, observer.failure)
            assertEquals(listOf(operation to fixture.request.jobId), observer.calls)
            assertEquals(0, store.session.renewals + store.session.completions + store.session.failureReports)
        }
    }

    private fun invoke(operation: CoordinationOperation, store: CoordinationStoreFake, observer: RecordingCoordinationObserver, request: AttemptRequest): TransitionOutcome = when (operation) {
        CoordinationOperation.RENEW -> RenewExtraction(store, observer, Duration.ofSeconds(30)).renew(request)
        CoordinationOperation.COMPLETE -> CompleteExtraction(store, observer).complete(CompletionRequest(DomainFixtures.result.copy(jobId = request.jobId, attemptId = request.attemptId), request.executorId))
        CoordinationOperation.FAIL -> FailExtraction(store, observer).fail(FailureRequest(fixture.report.copy(jobId = request.jobId, attemptId = request.attemptId), request.executorId))
        else -> error("Operação fora do cenário de teste.")
    }
}
