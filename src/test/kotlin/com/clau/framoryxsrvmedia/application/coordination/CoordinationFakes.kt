package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.application.port.out.CoordinationObserver
import com.clau.framoryxsrvmedia.application.port.out.ExecutionCoordinationStore
import com.clau.framoryxsrvmedia.application.port.out.LockedExtraction
import com.clau.framoryxsrvmedia.domain.DomainFixtures
import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob
import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation
import com.clau.framoryxsrvmedia.domain.entity.ExecutionCompletion
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import java.time.Instant

internal class CoordinationSessionFake(
    override val job: ExtractionJob = DomainFixtures.job,
    override var source: ObjectReference = DomainFixtures.source,
    override var observedAt: Instant = DomainFixtures.now,
) : LockedExtraction {
    override var currentReservation: ExecutionReservation? = null
    override var completion: ExecutionCompletion? = null
    val history = mutableMapOf<String, ExecutionReservation>()
    val failures = mutableMapOf<String, ExecutionFailure>()
    var renewals = 0
        private set
    var completions = 0
        private set
    var failureReports = 0
        private set
    var writes = 0
        private set
    var recoveries = 0
        private set
    var exhaustions = 0
        private set

    override val attemptCount: Int get() = history.size

    override fun acquisition(key: String): ExecutionReservation? = history[key]
    override fun attempt(attemptId: String): ExecutionReservation? = history.values.find { it.attempt.id == attemptId }
    override fun failure(attemptId: String): ExecutionFailure? = failures[attemptId]

    override fun renew(leaseExpiresAt: Instant) {
        renewals++
        val renewed = checkNotNull(currentReservation).copy(leaseExpiresAt = leaseExpiresAt)
        currentReservation = renewed
        history[renewed.acquisitionKey] = renewed
    }

    override fun complete(completion: ExecutionCompletion) {
        completions++
        this.completion = completion
    }

    override fun fail(failure: ExecutionFailure) {
        failureReports++
        failures[failure.report.attemptId] = failure
    }

    override fun recover(replacement: ExecutionReservation) {
        val interrupted = checkNotNull(currentReservation)
        check(!interrupted.isActiveAt(observedAt) && completion == null && failures[interrupted.attempt.id] == null)
        recoveries++
        currentReservation = replacement
        history[replacement.acquisitionKey] = replacement
    }

    override fun exhaust(failure: ExecutionFailure) {
        val interrupted = checkNotNull(currentReservation)
        check(!interrupted.isActiveAt(observedAt) && failure.report.attemptId == interrupted.attempt.id)
        exhaustions++
        failures[failure.report.attemptId] = failure
    }

    override fun reserve(reservation: ExecutionReservation) {
        writes++
        currentReservation = reservation
        history[reservation.acquisitionKey] = reservation
    }

    fun seed(reservation: ExecutionReservation, current: Boolean = true) {
        history[reservation.acquisitionKey] = reservation
        if (current) currentReservation = reservation
    }
}

internal class CoordinationStoreFake(val session: CoordinationSessionFake = CoordinationSessionFake()) : ExecutionCoordinationStore {
    var exists = true
    var failure: RuntimeException? = null
    var acquisitions = 0
        private set
    var lookups = 0
        private set

    override fun <T : Any> withJob(jobId: String, action: (LockedExtraction) -> T): T? {
        acquisitions++
        failure?.let { throw it }
        return if (exists && jobId == session.job.id) action(session) else null
    }

    override fun snapshot(jobId: String): ExecutionSnapshot? {
        lookups++
        failure?.let { throw it }
        return if (exists && jobId == session.job.id) ExecutionSnapshot(session.currentReservation, session.observedAt, session.completion, session.currentReservation?.let { session.failure(it.attempt.id) }) else null
    }
}

internal class RecordingCoordinationObserver : CoordinationObserver {
    val calls = mutableListOf<Pair<CoordinationOperation, String>>()
    var failure: Throwable? = null
        private set
    var outcome: CoordinationOutcome? = null
        private set

    override fun <T : CoordinationOutcome> observe(operation: CoordinationOperation, jobId: String, action: () -> T): T {
        calls += operation to jobId
        try {
            return action().also { outcome = it }
        } catch (error: Throwable) {
            failure = error
            throw error
        }
    }
}
