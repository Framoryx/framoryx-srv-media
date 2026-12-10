package com.clau.framoryxsrvmedia.application.usecase

import com.clau.framoryxsrvmedia.application.coordination.CoordinationRejection
import com.clau.framoryxsrvmedia.application.coordination.AttemptRequest
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import com.clau.framoryxsrvmedia.application.coordination.FailureRequest
import com.clau.framoryxsrvmedia.application.coordination.TransitionOutcome
import com.clau.framoryxsrvmedia.application.port.out.CoordinationObserver
import com.clau.framoryxsrvmedia.application.port.out.ExecutionCoordinationStore
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure

class FailExtraction(store: ExecutionCoordinationStore, observer: CoordinationObserver) {
    private val transitions = AttemptTransitions(store, observer)

    fun fail(request: FailureRequest): TransitionOutcome {
        val report = request.report
        return transitions.run(CoordinationOperation.FAIL, AttemptRequest(report.jobId, report.attemptId, request.executorId)) { session, reservation ->
            session.failure(report.attemptId)?.let { previous ->
                return@run if (previous.report == report) TransitionOutcome.Failed(previous)
                else TransitionOutcome.Rejected(CoordinationRejection.FAILURE_CONFLICT)
            }
            if (!session.isCurrent(reservation)) return@run TransitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE)
            val failure = ExecutionFailure(report, session.observedAt)
            session.fail(failure)
            TransitionOutcome.Failed(failure)
        }
    }
}
