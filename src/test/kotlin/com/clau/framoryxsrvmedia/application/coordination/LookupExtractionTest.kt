package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.application.usecase.LookupExtraction
import com.clau.framoryxsrvmedia.domain.DomainFixtures
import com.clau.framoryxsrvmedia.domain.entity.ExtractionAttempt
import com.clau.framoryxsrvmedia.domain.entity.ExecutionCompletion
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation
import com.clau.framoryxsrvmedia.domain.exception.DomainValidationException
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class LookupExtractionTest {
    private val reservation = ExecutionReservation(
        ExtractionAttempt("attempt-1", DomainFixtures.job.id, DomainFixtures.now),
        "acquisition-1", "executor-1", DomainFixtures.source, ObjectReference("archives", "attempt-1.zip"),
        DomainFixtures.now.plusSeconds(30),
    )

    @Test
    fun `lookup distinguishes missing job and registered job without an assignment`() {
        for (exists in listOf(false, true)) {
            val store = CoordinationStoreFake().apply { this.exists = exists }
            val observer = RecordingCoordinationObserver()
            val expected = if (exists) LookupOutcome.Unassigned else LookupOutcome.NotFound

            assertEquals(expected, LookupExtraction(store, observer).lookup(DomainFixtures.job.id))
            assertEquals(listOf(CoordinationOperation.LOOKUP to DomainFixtures.job.id), observer.calls)
            assertEquals(1, store.lookups)
            assertEquals(0, store.acquisitions)
            assertEquals(0, store.session.writes)
        }
    }

    @Test
    fun `lookup reports only the live attempt summary and never renews or creates a reservation`() {
        val store = CoordinationStoreFake()
        store.session.seed(reservation)
        val observer = RecordingCoordinationObserver()
        val lookup = LookupExtraction(store, observer)

        repeat(2) {
            assertEquals(LookupOutcome.Active(reservation.attempt.id, reservation.leaseExpiresAt), lookup.lookup(DomainFixtures.job.id))
        }
        assertEquals(reservation, store.session.currentReservation)
        assertEquals(mapOf(reservation.acquisitionKey to reservation), store.session.history)
        assertEquals(0, store.acquisitions)
        assertEquals(0, store.session.writes)
        assertEquals(2, store.lookups)
    }

    @Test
    fun `expiry is evaluated at the authoritative snapshot time including the exact boundary`() {
        val cases = listOf(
            reservation.leaseExpiresAt.minusNanos(1) to LookupOutcome.Active(reservation.attempt.id, reservation.leaseExpiresAt),
            reservation.leaseExpiresAt to LookupOutcome.Unassigned,
            reservation.leaseExpiresAt.plusNanos(1) to LookupOutcome.Unassigned,
        )
        for ((observedAt, expected) in cases) {
            val store = CoordinationStoreFake()
            store.session.seed(reservation)
            store.session.observedAt = observedAt

            assertEquals(expected, LookupExtraction(store, RecordingCoordinationObserver()).lookup(DomainFixtures.job.id))
            assertEquals(reservation, store.session.currentReservation)
            assertEquals(0, store.session.writes)
            assertEquals(0, store.acquisitions)
        }
    }

    @Test
    fun `historical acquisitions do not make an unassigned job appear active`() {
        val store = CoordinationStoreFake()
        store.session.seed(reservation, current = false)

        assertEquals(LookupOutcome.Unassigned, LookupExtraction(store, RecordingCoordinationObserver()).lookup(DomainFixtures.job.id))
        assertEquals(mapOf(reservation.acquisitionKey to reservation), store.session.history)
        assertEquals(0, store.session.writes)
    }

    @Test
    fun `lookup exposes official completion after lease expiry and hides failed attempts without mutation`() {
        val fixture = ExecutionLifecycleFixtures
        val store = fixture.store()
        val lookup = LookupExtraction(store, RecordingCoordinationObserver())
        val failure = ExecutionFailure(fixture.report, DomainFixtures.now)
        store.session.failures[fixture.request.attemptId] = failure
        assertEquals(LookupOutcome.Unassigned, lookup.lookup(fixture.request.jobId))
        val completion = ExecutionCompletion(DomainFixtures.result, DomainFixtures.now)
        store.session.completion = completion
        store.session.observedAt = fixture.reservation.leaseExpiresAt.plusSeconds(100)
        assertEquals(LookupOutcome.Completed(completion), lookup.lookup(fixture.request.jobId))
        assertEquals(0, store.session.renewals + store.session.completions + store.session.failureReports + store.session.writes)
        assertEquals(0, store.acquisitions)
    }

    @Test
    fun `invalid identifiers fail before observation or persistence`() {
        val store = CoordinationStoreFake()
        val observer = RecordingCoordinationObserver()
        for (invalid in listOf("", " ", "\t\n", "\u2003")) {
            assertFailsWith<DomainValidationException> { LookupExtraction(store, observer).lookup(invalid) }
        }
        assertEquals(emptyList(), observer.calls)
        assertEquals(0, store.lookups)
        assertEquals(0, store.acquisitions)
    }

    @Test
    fun `opaque job identifiers are preserved during lookup`() {
        val job = DomainFixtures.job.copy(id = " job / 日本 😀 ")
        val store = CoordinationStoreFake(CoordinationSessionFake(job = job))
        val observer = RecordingCoordinationObserver()

        assertEquals(LookupOutcome.Unassigned, LookupExtraction(store, observer).lookup(job.id))
        assertEquals(listOf(CoordinationOperation.LOOKUP to job.id), observer.calls)
    }

    @Test
    fun `read failures propagate through the observed operation without changing state`() {
        val store = CoordinationStoreFake()
        val observer = RecordingCoordinationObserver()
        val failure = IllegalStateException("Falha controlada na consulta.")
        store.failure = failure

        assertSame(failure, assertFailsWith<IllegalStateException> { LookupExtraction(store, observer).lookup(DomainFixtures.job.id) })
        assertSame(failure, observer.failure)
        assertEquals(listOf(CoordinationOperation.LOOKUP to DomainFixtures.job.id), observer.calls)
        assertEquals(0, store.session.writes)
    }
}
