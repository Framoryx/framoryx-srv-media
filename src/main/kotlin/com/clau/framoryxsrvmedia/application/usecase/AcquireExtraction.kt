package com.clau.framoryxsrvmedia.application.usecase

import com.clau.framoryxsrvmedia.application.coordination.AcquisitionOutcome
import com.clau.framoryxsrvmedia.application.coordination.AcquisitionRequest
import com.clau.framoryxsrvmedia.application.coordination.AttemptExhaustion
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import com.clau.framoryxsrvmedia.application.coordination.CoordinationRejection
import com.clau.framoryxsrvmedia.application.coordination.RecoveryPolicy
import com.clau.framoryxsrvmedia.application.coordination.validatedLeaseDuration
import com.clau.framoryxsrvmedia.application.port.out.ArchiveDestinationFactory
import com.clau.framoryxsrvmedia.application.port.out.AttemptIdGenerator
import com.clau.framoryxsrvmedia.application.port.out.CoordinationObserver
import com.clau.framoryxsrvmedia.application.port.out.ExecutionCoordinationStore
import com.clau.framoryxsrvmedia.application.port.out.LockedExtraction
import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation
import com.clau.framoryxsrvmedia.domain.entity.ExtractionAttempt
import java.time.Duration

class AcquireExtraction(
    private val store: ExecutionCoordinationStore,
    private val destinations: ArchiveDestinationFactory,
    private val ids: AttemptIdGenerator,
    private val observer: CoordinationObserver,
    private val leaseDuration: Duration,
    private val recovery: RecoveryPolicy = RecoveryPolicy.Disabled,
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
        val current = session.currentReservation
        current?.let { session.failure(it.attempt.id) }?.let { return AcquisitionOutcome.Failed(it) }
        previous?.let { return replay(session, it) }
        return when {
            current == null -> assign(request, session) { session.reserve(it) }
            current.isActiveAt(session.observedAt) -> AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_UNAVAILABLE)
            else -> afterInterruption(request, session, current)
        }
    }

    private fun afterInterruption(request: AcquisitionRequest, session: LockedExtraction, interrupted: ExecutionReservation): AcquisitionOutcome {
        val policy = recovery as? RecoveryPolicy.Enabled ?: return AcquisitionOutcome.Rejected(CoordinationRejection.JOB_NOT_ELIGIBLE)
        if (policy.allowsAnotherAttempt(session.attemptCount)) return assign(request, session) { session.recover(it) }
        val exhausted = AttemptExhaustion.failure(interrupted, session.observedAt)
        session.exhaust(exhausted)
        return AcquisitionOutcome.Failed(exhausted)
    }

    private fun assign(request: AcquisitionRequest, session: LockedExtraction, persist: (ExecutionReservation) -> Unit): AcquisitionOutcome {
        val attempt = ExtractionAttempt(ids.next(), session.job.id, session.observedAt)
        val reservation = ExecutionReservation(attempt, request.acquisitionKey, request.executorId,
            session.source, destinations.create(attempt), session.observedAt.plus(leaseDuration))
        persist(reservation)
        return AcquisitionOutcome.Assigned(session.job, reservation)
    }

    private fun replay(session: LockedExtraction, previous: ExecutionReservation): AcquisitionOutcome {
        if (previous.attempt.id != session.currentReservation?.attempt?.id || !previous.isActiveAt(session.observedAt)) {
            return AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE)
        }
        return AcquisitionOutcome.Assigned(session.job, previous)
    }
}
