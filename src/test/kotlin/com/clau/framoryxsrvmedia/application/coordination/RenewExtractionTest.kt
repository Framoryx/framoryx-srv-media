package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.application.usecase.RenewExtraction
import com.clau.framoryxsrvmedia.domain.DomainFixtures
import com.clau.framoryxsrvmedia.domain.entity.ExecutionCompletion
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

class RenewExtractionTest {
    private val fixture = ExecutionLifecycleFixtures

    @Test
    fun `renewal uses the database clock and persists the new authoritative lease`() {
        val store = fixture.store()
        store.session.observedAt = DomainFixtures.now.plusSeconds(12)
        val observer = RecordingCoordinationObserver()

        val outcome = assertIs<TransitionOutcome.Renewed>(RenewExtraction(store, observer, Duration.ofMillis(30_250)).renew(fixture.request))

        assertEquals(DomainFixtures.now.plusMillis(42_250), outcome.reservation.leaseExpiresAt)
        assertEquals(outcome.reservation, store.session.currentReservation)
        assertEquals(outcome.reservation, store.session.history[fixture.reservation.acquisitionKey])
        assertEquals(1, store.session.renewals)
        assertEquals(0, store.session.writes)
        assertEquals(listOf(CoordinationOperation.RENEW to fixture.request.jobId), observer.calls)
        assertSame(outcome, observer.outcome)
    }

    @Test
    fun `renewal never shortens an existing lease`() {
        val store = fixture.store()
        val outcome = assertIs<TransitionOutcome.Renewed>(RenewExtraction(store, RecordingCoordinationObserver(), Duration.ofMillis(1)).renew(fixture.request))
        assertEquals(fixture.reservation, outcome.reservation)
        assertEquals(fixture.reservation, store.session.currentReservation)
    }

    @Test
    fun `expired replaced failed and completed attempts cannot renew`() {
        val states: List<(CoordinationSessionFake) -> Unit> = listOf(
            { it.observedAt = fixture.reservation.leaseExpiresAt },
            { it.observedAt = fixture.reservation.leaseExpiresAt.plusNanos(1) },
            { it.currentReservation = null },
            { it.seed(fixture.reservation.copy(attempt = DomainFixtures.attempt.copy(id = "replacement"), acquisitionKey = "other")) },
            { it.failures[fixture.request.attemptId] = ExecutionFailure(fixture.report, DomainFixtures.now) },
            { it.completion = ExecutionCompletion(DomainFixtures.result, DomainFixtures.now) },
        )
        for (state in states) {
            val store = fixture.store()
            state(store.session)
            assertEquals(TransitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE), RenewExtraction(store, RecordingCoordinationObserver(), Duration.ofSeconds(30)).renew(fixture.request))
            assertEquals(0, store.session.renewals)
        }
    }

    @Test
    fun `owner binding is checked before disclosing expired attempt state`() {
        val store = fixture.store()
        store.session.observedAt = fixture.reservation.leaseExpiresAt
        assertEquals(TransitionOutcome.Rejected(CoordinationRejection.ACQUISITION_OWNER_MISMATCH), RenewExtraction(store, RecordingCoordinationObserver(), Duration.ofSeconds(30)).renew(fixture.request.copy(executorId = "other")))
        assertEquals(0, store.session.renewals)
    }

    @Test
    fun `duration requires positive exact milliseconds without overflow`() {
        val store = fixture.store()
        for (duration in listOf(Duration.ZERO, Duration.ofMillis(-1), Duration.ofNanos(1), Duration.ofNanos(1_000_001))) {
            assertFailsWith<IllegalArgumentException> { RenewExtraction(store, RecordingCoordinationObserver(), duration) }
        }
        assertFailsWith<ArithmeticException> { RenewExtraction(store, RecordingCoordinationObserver(), Duration.ofSeconds(Long.MAX_VALUE)) }
        assertEquals(0, store.acquisitions)
    }
}
