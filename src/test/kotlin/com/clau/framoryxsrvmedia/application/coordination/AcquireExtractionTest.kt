package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.application.port.out.ArchiveDestinationFactory
import com.clau.framoryxsrvmedia.application.port.out.AttemptIdGenerator
import com.clau.framoryxsrvmedia.application.usecase.AcquireExtraction
import com.clau.framoryxsrvmedia.domain.DomainFixtures
import com.clau.framoryxsrvmedia.domain.entity.ExtractionAttempt
import com.clau.framoryxsrvmedia.domain.entity.ExecutionCompletion
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation
import com.clau.framoryxsrvmedia.domain.exception.DomainValidationException
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

class AcquireExtractionTest {
    private val duration = Duration.ofSeconds(30)
    private val destination = ObjectReference("archives", "attempts/attempt-1.zip", "result-version")
    private val request = AcquisitionRequest(DomainFixtures.job.id, "acquisition-1", "executor-1")

    @Test
    fun `initial acquisition persists exactly one grant using the authoritative store clock`() {
        val harness = Harness(duration = Duration.ofMillis(250))
        harness.store.session.observedAt = DomainFixtures.now.plusSeconds(120)

        val assigned = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(request))

        assertEquals(DomainFixtures.job, assigned.job)
        assertEquals("attempt-1", assigned.reservation.attempt.id)
        assertEquals(request.jobId, assigned.reservation.attempt.jobId)
        assertEquals(harness.store.session.observedAt, assigned.reservation.attempt.createdAt)
        assertEquals(harness.store.session.observedAt.plusMillis(250), assigned.reservation.leaseExpiresAt)
        assertEquals(DomainFixtures.source, assigned.reservation.source)
        assertEquals(destination, assigned.reservation.destination)
        assertEquals(request.acquisitionKey, assigned.reservation.acquisitionKey)
        assertEquals(request.executorId, assigned.reservation.executorId)
        assertEquals(1, harness.store.session.writes)
        assertEquals(1, harness.generatedIds)
        assertEquals(1, harness.generatedDestinations)
        assertEquals(listOf(CoordinationOperation.ACQUIRE to request.jobId), harness.observer.calls)
        assertSame(assigned, harness.observer.outcome)
    }

    @Test
    fun `lost acquisition response can be replayed without extending lease or allocating again`() {
        val harness = Harness()
        val first = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(request))
        harness.store.session.observedAt = DomainFixtures.now.plusSeconds(10)
        harness.store.session.source = ObjectReference("other", "changed-source.mp4")

        val replay = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(request))

        assertEquals(first, replay)
        assertEquals(DomainFixtures.now.plus(duration), replay.reservation.leaseExpiresAt)
        assertEquals(1, harness.generatedIds)
        assertEquals(1, harness.generatedDestinations)
        assertEquals(1, harness.store.session.writes)
    }

    @Test
    fun `replay observes the persisted current lease rather than the original response`() {
        val harness = Harness()
        val first = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(request))
        val renewed = first.reservation.copy(leaseExpiresAt = first.reservation.leaseExpiresAt.plusSeconds(20))
        harness.store.session.seed(renewed)
        harness.store.session.observedAt = DomainFixtures.now.plusSeconds(10)

        val replay = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(request))

        assertEquals(renewed, replay.reservation)
        assertEquals(1, harness.generatedIds)
        assertEquals(1, harness.generatedDestinations)
        assertEquals(1, harness.store.session.writes)
    }

    @Test
    fun `another acquisition is unavailable while the existing attempt is active`() {
        val harness = Harness()
        harness.useCase.acquire(request)

        val result = harness.useCase.acquire(request.copy(acquisitionKey = "independent-acquisition"))

        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_UNAVAILABLE), result)
        assertEquals(1, harness.generatedIds)
        assertEquals(1, harness.generatedDestinations)
        assertEquals(1, harness.store.session.writes)
    }

    @Test
    fun `expired acquisitions cannot be replayed or automatically replaced`() {
        data class Case(val key: String, val elapsed: Long, val expected: CoordinationRejection)
        val cases = listOf(
            Case(request.acquisitionKey, 30, CoordinationRejection.ATTEMPT_OBSOLETE),
            Case(request.acquisitionKey, 31, CoordinationRejection.ATTEMPT_OBSOLETE),
            Case("new-acquisition", 30, CoordinationRejection.JOB_NOT_ELIGIBLE),
            Case("new-acquisition", 31, CoordinationRejection.JOB_NOT_ELIGIBLE),
        )
        for (case in cases) {
            val harness = Harness()
            val initial = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(request))
            harness.store.session.observedAt = DomainFixtures.now.plusSeconds(case.elapsed)

            assertEquals(AcquisitionOutcome.Rejected(case.expected), harness.useCase.acquire(request.copy(acquisitionKey = case.key)))
            assertEquals(initial.reservation, harness.store.session.currentReservation)
            assertEquals(1, harness.store.session.history.size)
            assertEquals(1, harness.store.session.writes)
            assertEquals(1, harness.generatedIds)
            assertEquals(1, harness.generatedDestinations)
        }
    }

    @Test
    fun `historical acquisition keys are never recycled even if their old lease is still in the future`() {
        for (hasReplacement in listOf(false, true)) {
            val harness = Harness()
            val historical = reservation("historical", request.acquisitionKey)
            harness.store.session.seed(historical, current = false)
            if (hasReplacement) harness.store.session.seed(reservation("replacement", "replacement-key"))

            val result = harness.useCase.acquire(request)

            assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE), result)
            assertEquals(0, harness.store.session.writes)
            assertEquals(0, harness.generatedIds)
            assertEquals(0, harness.generatedDestinations)
            assertEquals(historical, harness.store.session.history[request.acquisitionKey])
        }
    }

    @Test
    fun `the same key does not transfer authorization to a different executor`() {
        val harness = Harness()
        val initial = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(request))

        val result = harness.useCase.acquire(request.copy(executorId = "other-executor"))

        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ACQUISITION_OWNER_MISMATCH), result)
        assertEquals(initial.reservation, harness.store.session.currentReservation)
        assertEquals(1, harness.generatedIds)
        assertEquals(1, harness.generatedDestinations)
        assertEquals(1, harness.store.session.writes)
    }

    @Test
    fun `missing jobs do not allocate a destination or attempt`() {
        val harness = Harness()
        harness.store.exists = false

        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.JOB_NOT_FOUND), harness.useCase.acquire(request))
        assertEquals(0, harness.generatedIds)
        assertEquals(0, harness.generatedDestinations)
        assertEquals(0, harness.store.session.writes)
        assertNull(harness.store.session.currentReservation)
    }

    @Test
    fun `source collision is rejected before recording a reservation regardless of object version`() {
        for (version in listOf<String?>(null, "different-version")) {
            val harness = Harness(allocatedDestination = DomainFixtures.source.copy(versionId = version))

            assertFailsWith<DomainValidationException> { harness.useCase.acquire(request) }

            assertEquals(0, harness.store.session.writes)
            assertNull(harness.store.session.currentReservation)
            assertEquals(0, harness.store.session.history.size)
            assertIs<DomainValidationException>(harness.observer.failure)
        }
    }

    @Test
    fun `persistence failure propagates through the observed operation without assigning anything`() {
        val harness = Harness()
        val failure = IllegalStateException("Falha controlada na persistência.")
        harness.store.failure = failure

        assertSame(failure, assertFailsWith<IllegalStateException> { harness.useCase.acquire(request) })
        assertSame(failure, harness.observer.failure)
        assertEquals(listOf(CoordinationOperation.ACQUIRE to request.jobId), harness.observer.calls)
        assertEquals(0, harness.generatedIds)
        assertEquals(0, harness.generatedDestinations)
        assertEquals(0, harness.store.session.writes)
    }

    @Test
    fun `opaque identifiers including whitespace and Unicode are preserved`() {
        val job = DomainFixtures.job.copy(id = " job / 日本 😀 ")
        val harness = Harness(store = CoordinationStoreFake(CoordinationSessionFake(job = job)))
        val opaque = AcquisitionRequest(job.id, " acquisition / 日本 😀 ", " executor / 日本 😀 ")

        val assigned = assertIs<AcquisitionOutcome.Assigned>(harness.useCase.acquire(opaque))

        assertEquals(job.id, assigned.job.id)
        assertEquals(job.id, assigned.reservation.attempt.jobId)
        assertEquals(opaque.acquisitionKey, assigned.reservation.acquisitionKey)
        assertEquals(opaque.executorId, assigned.reservation.executorId)
    }

    @Test
    fun `acquisition identifiers must be explicitly nonblank`() {
        for (invalid in listOf("", " ", "\t\n", "\u2003")) {
            assertFailsWith<DomainValidationException> { request.copy(jobId = invalid) }
            assertFailsWith<DomainValidationException> { request.copy(acquisitionKey = invalid) }
            assertFailsWith<DomainValidationException> { request.copy(executorId = invalid) }
        }
    }

    @Test
    fun `lease duration must be positive precise in milliseconds and technically representable`() {
        for (invalid in listOf(Duration.ZERO, Duration.ofMillis(-1), Duration.ofNanos(1), Duration.ofNanos(1_000_001))) {
            assertFailsWith<IllegalArgumentException> { Harness(duration = invalid) }
        }
        assertFailsWith<ArithmeticException> { Harness(duration = Duration.ofSeconds(Long.MAX_VALUE)) }
    }

    @Test
    fun `official completion is replayed without allocation but never bypasses historical owner binding`() {
        val harness = Harness()
        harness.useCase.acquire(request)
        val completion = ExecutionCompletion(DomainFixtures.result, DomainFixtures.now)
        harness.store.session.completion = completion
        harness.store.session.observedAt = DomainFixtures.now.plusSeconds(100)
        for (key in listOf(request.acquisitionKey, "new-key")) {
            assertEquals(AcquisitionOutcome.Completed(completion), harness.useCase.acquire(request.copy(acquisitionKey = key)))
        }
        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ACQUISITION_OWNER_MISMATCH), harness.useCase.acquire(request.copy(executorId = "other")))
        assertEquals(1, harness.generatedIds)
        assertEquals(1, harness.generatedDestinations)
        assertEquals(1, harness.store.session.writes)
    }

    @Test
    fun `terminal failure is recognized for any key and never creates an automatic retry`() {
        val harness = Harness()
        harness.useCase.acquire(request)
        val report = ExecutionLifecycleFixtures.report
        val failure = ExecutionFailure(report, DomainFixtures.now)
        harness.store.session.failures[report.attemptId] = failure
        assertEquals(AcquisitionOutcome.Failed(failure), harness.useCase.acquire(request))
        assertEquals(AcquisitionOutcome.Failed(failure), harness.useCase.acquire(request.copy(acquisitionKey = "new-key")))
        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ACQUISITION_OWNER_MISMATCH), harness.useCase.acquire(request.copy(executorId = "other")))
        assertEquals(1, harness.generatedIds)
        assertEquals(1, harness.generatedDestinations)
        assertEquals(1, harness.store.session.writes)
    }

    private fun reservation(attemptId: String, key: String) = ExecutionReservation(
        ExtractionAttempt(attemptId, request.jobId, DomainFixtures.now), key, request.executorId,
        DomainFixtures.source, destination, DomainFixtures.now.plus(duration),
    )

    private class Harness(
        val store: CoordinationStoreFake = CoordinationStoreFake(),
        val observer: RecordingCoordinationObserver = RecordingCoordinationObserver(),
        duration: Duration = Duration.ofSeconds(30),
        allocatedDestination: ObjectReference = ObjectReference("archives", "attempts/attempt-1.zip", "result-version"),
    ) {
        var generatedIds = 0
            private set
        var generatedDestinations = 0
            private set
        val useCase = AcquireExtraction(
            store,
            ArchiveDestinationFactory { generatedDestinations++; allocatedDestination },
            AttemptIdGenerator { generatedIds++; "attempt-1" },
            observer,
            duration,
        )
    }
}
