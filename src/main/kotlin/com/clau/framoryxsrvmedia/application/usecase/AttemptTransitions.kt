package com.clau.framoryxsrvmedia.application.usecase

import com.clau.framoryxsrvmedia.application.coordination.CoordinationRejection
import com.clau.framoryxsrvmedia.application.coordination.AttemptRequest
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import com.clau.framoryxsrvmedia.application.coordination.TransitionOutcome
import com.clau.framoryxsrvmedia.application.port.out.CoordinationObserver
import com.clau.framoryxsrvmedia.application.port.out.ExecutionCoordinationStore
import com.clau.framoryxsrvmedia.application.port.out.LockedExtraction
import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation

internal class AttemptTransitions(private val store: ExecutionCoordinationStore, private val observer: CoordinationObserver) {
    fun run(operation: CoordinationOperation, request: AttemptRequest,
            action: (LockedExtraction, ExecutionReservation) -> TransitionOutcome): TransitionOutcome =
        observer.observe(operation, request.jobId) {
            store.withJob(request.jobId) { session ->
                val reservation = session.attempt(request.attemptId)
                when {
                    reservation == null -> TransitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE)
                    reservation.executorId != request.executorId -> TransitionOutcome.Rejected(CoordinationRejection.ACQUISITION_OWNER_MISMATCH)
                    else -> action(session, reservation)
                }
            } ?: TransitionOutcome.Rejected(CoordinationRejection.JOB_NOT_FOUND)
        }
}

internal fun LockedExtraction.isCurrent(reservation: ExecutionReservation): Boolean =
    currentReservation?.attempt?.id == reservation.attempt.id && completion == null &&
        failure(reservation.attempt.id) == null && reservation.isActiveAt(observedAt)
