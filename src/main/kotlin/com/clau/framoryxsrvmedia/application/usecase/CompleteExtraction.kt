package com.clau.framoryxsrvmedia.application.usecase

import com.clau.framoryxsrvmedia.application.coordination.CoordinationRejection
import com.clau.framoryxsrvmedia.application.coordination.AttemptRequest
import com.clau.framoryxsrvmedia.application.coordination.CompletionRequest
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import com.clau.framoryxsrvmedia.application.coordination.TransitionOutcome
import com.clau.framoryxsrvmedia.application.port.out.CoordinationObserver
import com.clau.framoryxsrvmedia.application.port.out.ExecutionCoordinationStore
import com.clau.framoryxsrvmedia.application.port.out.LockedExtraction
import com.clau.framoryxsrvmedia.domain.entity.ExecutionCompletion
import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionResult

class CompleteExtraction(store: ExecutionCoordinationStore, observer: CoordinationObserver) {
    private val transitions = AttemptTransitions(store, observer)

    fun complete(request: CompletionRequest): TransitionOutcome {
        val result = request.result.canonical()
        val identity = AttemptRequest(result.jobId, result.attemptId, request.executorId)
        return transitions.run(CoordinationOperation.COMPLETE, identity) { session, reservation ->
            completeLocked(session, reservation, result)
        }
    }

    private fun completeLocked(session: LockedExtraction, reservation: ExecutionReservation, result: ExtractionResult): TransitionOutcome {
        session.completion?.let { accepted ->
            return when {
                accepted.result.attemptId != result.attemptId -> TransitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE)
                accepted.result.canonical() != result -> TransitionOutcome.Rejected(CoordinationRejection.RESULT_CONFLICT)
                else -> TransitionOutcome.Completed(accepted)
            }
        }
        if (!session.isCurrent(reservation)) return TransitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE)
        if (!matchesAssignment(session, reservation, result)) return TransitionOutcome.Rejected(CoordinationRejection.INVALID_RESULT)
        val completion = ExecutionCompletion(result, session.observedAt)
        session.complete(completion)
        return TransitionOutcome.Completed(completion)
    }

    private fun matchesAssignment(session: LockedExtraction, reservation: ExecutionReservation, result: ExtractionResult): Boolean {
        val destination = reservation.destination
        val fixedVersion = destination.versionId?.takeIf { it.isNotEmpty() }
        return result.videoId == session.job.videoId && result.archive.bucket == destination.bucket &&
            result.archive.key == destination.key && (fixedVersion == null || result.archive.versionId == fixedVersion)
    }
}

private fun ExtractionResult.canonical(): ExtractionResult =
    copy(archive = archive.copy(versionId = archive.versionId?.takeIf { it.isNotEmpty() }))
