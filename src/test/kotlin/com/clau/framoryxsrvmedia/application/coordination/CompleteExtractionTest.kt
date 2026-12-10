package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.application.usecase.CompleteExtraction
import com.clau.framoryxsrvmedia.domain.DomainFixtures
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

class CompleteExtractionTest {
    private val fixture = ExecutionLifecycleFixtures

    @Test
    fun `completion preserves exact large counters nanoseconds and database completion time`() {
        val store = fixture.store()
        store.session.observedAt = DomainFixtures.now.plusSeconds(4)
        val result = DomainFixtures.result.copy(frameCount = 9_007_199_254_740_993, archiveSizeBytes = 9_007_199_254_740_995, processingDuration = Duration.ofNanos(9_007_199_254_740_997))
        val observer = RecordingCoordinationObserver()

        val outcome = assertIs<TransitionOutcome.Completed>(CompleteExtraction(store, observer).complete(CompletionRequest(result, fixture.request.executorId)))

        assertEquals(result, outcome.completion.result)
        assertEquals(store.session.observedAt, outcome.completion.completedAt)
        assertEquals(outcome.completion, store.session.completion)
        assertEquals(1, store.session.completions)
        assertEquals(0, store.session.failureReports)
        assertEquals(listOf(CoordinationOperation.COMPLETE to fixture.request.jobId), observer.calls)
        assertSame(outcome, observer.outcome)
    }

    @Test
    fun `identical completion replays the original timestamp after expiry without another write`() {
        val store = fixture.store()
        val complete = CompleteExtraction(store, RecordingCoordinationObserver())
        val request = CompletionRequest(DomainFixtures.result, fixture.request.executorId)
        val first = assertIs<TransitionOutcome.Completed>(complete.complete(request))
        store.session.observedAt = fixture.reservation.leaseExpiresAt.plusSeconds(300)
        assertEquals(first, complete.complete(request))
        assertEquals(1, store.session.completions)
    }

    @Test
    fun `empty and absent archive versions are the same completion identity`() {
        for ((firstVersion, replayVersion) in listOf(null to "", "" to null)) {
            val store = fixture.store()
            val complete = CompleteExtraction(store, RecordingCoordinationObserver())
            fun request(version: String?) = CompletionRequest(DomainFixtures.result.copy(archive = DomainFixtures.result.archive.copy(versionId = version)), fixture.request.executorId)
            val first = assertIs<TransitionOutcome.Completed>(complete.complete(request(firstVersion)))
            store.session.observedAt = fixture.reservation.leaseExpiresAt
            assertEquals(first, complete.complete(request(replayVersion)))
            assertEquals(null, first.completion.result.archive.versionId)
            assertEquals(1, store.session.completions)
        }
    }

    @Test
    fun `every changed result field conflicts with the accepted completion even after expiry`() {
        val original = DomainFixtures.result
        val changes = listOf(
            original.copy(videoId = "another-video"),
            original.copy(archive = original.archive.copy(bucket = "other")),
            original.copy(archive = original.archive.copy(key = original.archive.key + " ")),
            original.copy(archive = original.archive.copy(versionId = "version")),
            original.copy(frameCount = original.frameCount + 1),
            original.copy(archiveSizeBytes = original.archiveSizeBytes + 1),
            original.copy(processingDuration = original.processingDuration.plusNanos(1)),
        )
        for (changed in changes) {
            val store = fixture.store()
            val complete = CompleteExtraction(store, RecordingCoordinationObserver())
            val accepted = assertIs<TransitionOutcome.Completed>(complete.complete(CompletionRequest(original, fixture.request.executorId)))
            store.session.observedAt = fixture.reservation.leaseExpiresAt
            assertEquals(TransitionOutcome.Rejected(CoordinationRejection.RESULT_CONFLICT), complete.complete(CompletionRequest(changed, fixture.request.executorId)))
            assertEquals(accepted.completion, store.session.completion)
            assertEquals(1, store.session.completions)
        }
    }

    @Test
    fun `result must match assigned video destination and any fixed object version`() {
        val original = DomainFixtures.result.copy(archive = DomainFixtures.result.archive.copy(versionId = "fixed"))
        val invalid = listOf(
            original.copy(videoId = "another-video"),
            original.copy(archive = original.archive.copy(bucket = "other")),
            original.copy(archive = original.archive.copy(key = "other.zip")),
            original.copy(archive = original.archive.copy(versionId = null)),
            original.copy(archive = original.archive.copy(versionId = "")),
            original.copy(archive = original.archive.copy(versionId = " fixed ")),
        )
        for (result in invalid) {
            val store = fixture.store()
            store.session.seed(fixture.reservation.copy(destination = original.archive.copy(versionId = "fixed")))
            assertEquals(TransitionOutcome.Rejected(CoordinationRejection.INVALID_RESULT), CompleteExtraction(store, RecordingCoordinationObserver()).complete(CompletionRequest(result, fixture.request.executorId)))
            assertEquals(0, store.session.completions)
        }
    }

    @Test
    fun `pinned versions are literal and unpinned destinations accept the returned storage version`() {
        for (fixed in listOf<String?>(null, "", " fixed ")) {
            val store = fixture.store()
            store.session.seed(fixture.reservation.copy(destination = DomainFixtures.result.archive.copy(versionId = fixed)))
            val version = fixed?.takeIf { it.isNotEmpty() } ?: "returned-version"
            val result = DomainFixtures.result.copy(archive = DomainFixtures.result.archive.copy(versionId = version))
            assertEquals(result, assertIs<TransitionOutcome.Completed>(CompleteExtraction(store, RecordingCoordinationObserver()).complete(CompletionRequest(result, fixture.request.executorId))).completion.result)
        }
    }

    @Test
    fun `owner mismatch hides both accepted replay and result conflict`() {
        for (changed in listOf(false, true)) {
            val store = fixture.store()
            val complete = CompleteExtraction(store, RecordingCoordinationObserver())
            complete.complete(CompletionRequest(DomainFixtures.result, fixture.request.executorId))
            val result = if (changed) DomainFixtures.result.copy(frameCount = 99) else DomainFixtures.result
            assertEquals(TransitionOutcome.Rejected(CoordinationRejection.ACQUISITION_OWNER_MISMATCH), complete.complete(CompletionRequest(result, "different-executor")))
            assertEquals(1, store.session.completions)
        }
    }

    @Test
    fun `expired superseded failed and unknown attempts cannot publish a result`() {
        val states: List<(CoordinationSessionFake) -> Unit> = listOf(
            { it.observedAt = fixture.reservation.leaseExpiresAt },
            { it.currentReservation = null },
            { it.seed(fixture.reservation.copy(attempt = DomainFixtures.attempt.copy(id = "replacement"), acquisitionKey = "replacement")) },
            { it.failures[fixture.request.attemptId] = ExecutionFailure(fixture.report, DomainFixtures.now) },
            { it.history.clear() },
        )
        for (state in states) {
            val store = fixture.store()
            state(store.session)
            assertEquals(TransitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE), CompleteExtraction(store, RecordingCoordinationObserver()).complete(CompletionRequest(DomainFixtures.result, fixture.request.executorId)))
            assertEquals(0, store.session.completions)
        }
    }

    @Test
    fun `another known attempt cannot replace an official completion`() {
        val store = fixture.store()
        val complete = CompleteExtraction(store, RecordingCoordinationObserver())
        val first = assertIs<TransitionOutcome.Completed>(complete.complete(CompletionRequest(DomainFixtures.result, fixture.request.executorId)))
        store.session.seed(fixture.reservation.copy(attempt = DomainFixtures.attempt.copy(id = "another-attempt"), acquisitionKey = "another-key"))
        val another = DomainFixtures.result.copy(attemptId = "another-attempt")
        assertEquals(TransitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE), complete.complete(CompletionRequest(another, fixture.request.executorId)))
        assertEquals(first.completion, store.session.completion)
        assertEquals(1, store.session.completions)
    }
}
