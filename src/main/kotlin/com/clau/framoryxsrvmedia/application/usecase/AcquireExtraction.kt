package com.clau.framoryxsrvmedia.application.usecase

import com.clau.framoryxsrvmedia.application.coordination.AcquisitionOutcome
import com.clau.framoryxsrvmedia.application.coordination.CoordinationRejection
import com.clau.framoryxsrvmedia.application.coordination.AcquisitionRequest
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import com.clau.framoryxsrvmedia.application.coordination.validatedLeaseDuration
import com.clau.framoryxsrvmedia.application.port.out.ArchiveDestinationFactory
import com.clau.framoryxsrvmedia.application.port.out.AttemptIdGenerator
import com.clau.framoryxsrvmedia.application.port.out.CoordinationObserver
import com.clau.framoryxsrvmedia.application.port.out.ExecutionCoordinationStore
import com.clau.framoryxsrvmedia.application.port.out.LockedExtraction
import com.clau.framoryxsrvmedia.domain.entity.ExtractionAttempt
import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation
import java.time.Duration

class AcquireExtraction(
    private val store: ExecutionCoordinationStore,
    private val destinations: ArchiveDestinationFactory,
    private val ids: AttemptIdGenerator,
    private val observer: CoordinationObserver,
    private val leaseDuration: Duration,
) {
    init {
        validatedLeaseDuration(leaseDuration)
    }

    fun acquire(request: AcquisitionRequest): AcquisitionOutcome = observer.observe(CoordinationOperation.ACQUIRE, request.jobId) {
        store.withJob(request.jobId) { session -> acquireLocked(request, session) }
            ?: AcquisitionOutcome.Rejected(CoordinationRejection.JOB_NOT_FOUND)
    }

    private fun acquireLocked(request: AcquisitionRequest, session: LockedExtraction): AcquisitionOutcome {
        val previous = session.acquisition(request.acquisitionKey)
        if (previous != null && previous.executorId != request.executorId) {
            return AcquisitionOutcome.Rejected(CoordinationRejection.ACQUISITION_OWNER_MISMATCH)
        }
        session.completion?.let { return AcquisitionOutcome.Completed(it) }
        previous?.let { return replay(session, it) }
        val current = session.currentReservation
        if (current != null && session.failure(current.attempt.id) != null) return AcquisitionOutcome.Rejected(CoordinationRejection.JOB_NOT_ELIGIBLE)
        if (current?.isActiveAt(session.observedAt) == true) return AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_UNAVAILABLE)
        if (current != null) return AcquisitionOutcome.Rejected(CoordinationRejection.JOB_NOT_ELIGIBLE)
        val attempt = ExtractionAttempt(ids.next(), session.job.id, session.observedAt)
        val reservation = ExecutionReservation(attempt, request.acquisitionKey, request.executorId,
            session.source, destinations.create(attempt), session.observedAt.plus(leaseDuration))
        session.reserve(reservation)
        return AcquisitionOutcome.Assigned(session.job, reservation)
    }

    private fun replay(session: LockedExtraction, previous: ExecutionReservation): AcquisitionOutcome {
        if (previous.attempt.id != session.currentReservation?.attempt?.id || session.failure(previous.attempt.id) != null || !previous.isActiveAt(session.observedAt)) {
            return AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE)
        }
        return AcquisitionOutcome.Assigned(session.job, previous)
    }
}
