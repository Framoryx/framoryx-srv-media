package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.application.port.out.ArchiveDestinationFactory
import com.clau.framoryxsrvmedia.application.port.out.AttemptIdGenerator
import com.clau.framoryxsrvmedia.application.usecase.AcquireExtraction
import com.clau.framoryxsrvmedia.domain.DomainFixtures
import com.clau.framoryxsrvmedia.domain.entity.ExecutionCompletion
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

class AcquireRecoveryTest {
    private val duration = Duration.ofSeconds(30)
    private val first = AcquisitionRequest(DomainFixtures.job.id, "delivery-1", "executor-1")
    private val second = first.copy(acquisitionKey = "delivery-2")

    @Test
    fun `new delivery after expiry creates a new attempt and preserves the interrupted reservation`() {
        val harness = Harness(RecoveryPolicy.Enabled(3))
        val interrupted = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(first)).reservation
        harness.expire(interrupted.leaseExpiresAt)

        val recovered = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(second)).reservation

        assertEquals("attempt-2", recovered.attempt.id)
        assertEquals(second.acquisitionKey, recovered.acquisitionKey)
        assertEquals(harness.session.observedAt, recovered.attempt.createdAt)
        assertEquals(harness.session.observedAt.plus(duration), recovered.leaseExpiresAt)
        assertNotEquals(interrupted.destination, recovered.destination)
        assertEquals(recovered, harness.session.currentReservation)
        assertEquals(interrupted, harness.session.history[first.acquisitionKey])
        assertEquals(1, harness.session.recoveries)
        assertEquals(1, harness.session.writes)
    }

    @Test
    fun `same delivery key never creates a new attempt after expiry`() {
        val harness = Harness(RecoveryPolicy.Enabled(3))
        val interrupted = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(first)).reservation
        harness.expire(interrupted.leaseExpiresAt.plusSeconds(5))

        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE), harness.useCase.acquire(first))
        assertEquals(interrupted, harness.session.currentReservation)
        assertEquals(0, harness.session.recoveries)
    }

    @Test
    fun `recovered attempt makes the interrupted key obsolete and keeps it bound to its executor`() {
        val harness = Harness(RecoveryPolicy.Enabled(3))
        val interrupted = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(first)).reservation
        harness.expire(interrupted.leaseExpiresAt)
        harness.useCase.acquire(second)

        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE), harness.useCase.acquire(first))
        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ACQUISITION_OWNER_MISMATCH),
            harness.useCase.acquire(first.copy(executorId = "other-executor")))
        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_UNAVAILABLE),
            harness.useCase.acquire(first.copy(acquisitionKey = "delivery-3")))
        assertEquals(2, harness.session.history.size)
    }

    @Test
    fun `old key from another executor is forbidden even when recovery would be possible`() {
        val harness = Harness(RecoveryPolicy.Enabled(3))
        val interrupted = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(first)).reservation
        harness.expire(interrupted.leaseExpiresAt)

        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ACQUISITION_OWNER_MISMATCH),
            harness.useCase.acquire(first.copy(executorId = "other-executor")))
        assertEquals(0, harness.session.recoveries)
    }

    @Test
    fun `an active reservation is never replaced before its exact expiry`() {
        val harness = Harness(RecoveryPolicy.Enabled(3))
        val current = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(first)).reservation
        harness.expire(current.leaseExpiresAt.minusNanos(1))

        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_UNAVAILABLE), harness.useCase.acquire(second))
        assertEquals(current, harness.session.currentReservation)
        assertEquals(0, harness.session.recoveries)
    }

    @Test
    fun `reaching the maximum records attempts exhausted once on the interrupted attempt`() {
        val harness = Harness(RecoveryPolicy.Enabled(2))
        val initial = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(first)).reservation
        harness.expire(initial.leaseExpiresAt)
        val last = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(second)).reservation
        harness.expire(last.leaseExpiresAt)

        val exhausted = assertIs<AcquisitionOutcome.Failed>(harness.useCase.acquire(first.copy(acquisitionKey = "delivery-3"))).failure

        assertEquals(last.attempt.id, exhausted.report.attemptId)
        assertEquals("attempts_exhausted", exhausted.report.code)
        assertEquals(AttemptExhaustion.MESSAGE, exhausted.report.message)
        assertEquals(harness.session.observedAt, exhausted.recordedAt)
        harness.expire(harness.session.observedAt.plusSeconds(60))
        for (key in listOf("delivery-4", second.acquisitionKey)) {
            assertEquals(AcquisitionOutcome.Failed(exhausted), harness.useCase.acquire(first.copy(acquisitionKey = key)))
        }
        assertEquals(1, harness.session.exhaustions)
        assertEquals(2, harness.session.history.size)
    }

    @Test
    fun `maximum of one exhausts the first interrupted attempt without a replacement`() {
        val harness = Harness(RecoveryPolicy.Enabled(1))
        val only = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(first)).reservation
        harness.expire(only.leaseExpiresAt)

        val exhausted = assertIs<AcquisitionOutcome.Failed>(harness.useCase.acquire(second)).failure

        assertEquals(only.attempt.id, exhausted.report.attemptId)
        assertEquals(0, harness.session.recoveries)
        assertEquals(1, harness.ids)
    }

    @Test
    fun `explicitly reported failure is terminal even with recovery enabled`() {
        val harness = Harness(RecoveryPolicy.Enabled(3))
        val current = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(first)).reservation
        val failure = ExecutionFailure(ExecutionLifecycleFixtures.report.copy(attemptId = current.attempt.id), DomainFixtures.now)
        harness.session.failures[current.attempt.id] = failure
        harness.expire(current.leaseExpiresAt.plusSeconds(60))

        assertEquals(AcquisitionOutcome.Failed(failure), harness.useCase.acquire(second))
        assertEquals(0, harness.session.recoveries + harness.session.exhaustions)
    }

    @Test
    fun `accepted completion takes precedence over recovery and exhaustion`() {
        val harness = Harness(RecoveryPolicy.Enabled(1))
        val current = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(first)).reservation
        val completion = ExecutionCompletion(DomainFixtures.result, DomainFixtures.now)
        harness.session.completion = completion
        harness.expire(current.leaseExpiresAt.plusSeconds(60))

        assertEquals(AcquisitionOutcome.Completed(completion), harness.useCase.acquire(second))
        assertEquals(0, harness.session.recoveries + harness.session.exhaustions)
    }

    @Test
    fun `disabled recovery keeps the previous rejection of an interrupted job`() {
        val harness = Harness(RecoveryPolicy.Disabled)
        val current = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(first)).reservation
        harness.expire(current.leaseExpiresAt)

        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.JOB_NOT_ELIGIBLE), harness.useCase.acquire(second))
        assertEquals(0, harness.session.recoveries + harness.session.exhaustions)
    }

    @Test
    fun `maximum attempts must be positive`() {
        for (invalid in listOf(0, -1)) assertFailsWith<IllegalArgumentException> { RecoveryPolicy.Enabled(invalid) }
    }

    private class Harness(policy: RecoveryPolicy) {
        val store = CoordinationStoreFake()
        val session get() = store.session
        var ids = 0
            private set
        val useCase = AcquireExtraction(
            store,
            ArchiveDestinationFactory { ObjectReference("archives", "attempts/${it.id}.zip") },
            AttemptIdGenerator { ids++; "attempt-$ids" },
            RecordingCoordinationObserver(),
            Duration.ofSeconds(30),
            policy,
        )

        fun expire(at: Instant) {
            session.observedAt = at
        }
    }
}
