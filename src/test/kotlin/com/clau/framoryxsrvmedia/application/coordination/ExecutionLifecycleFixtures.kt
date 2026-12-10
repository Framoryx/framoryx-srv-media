package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.domain.DomainFixtures
import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation
import com.clau.framoryxsrvmedia.domain.valueobject.FailureReport

internal object ExecutionLifecycleFixtures {
    val reservation = ExecutionReservation(
        DomainFixtures.attempt, "acquisition-1", "executor-1", DomainFixtures.source,
        DomainFixtures.result.archive, DomainFixtures.now.plusSeconds(30),
    )
    val request = AttemptRequest(DomainFixtures.job.id, reservation.attempt.id, reservation.executorId)
    val report = FailureReport(request.jobId, request.attemptId, "processing_failed", "Falha no processamento.")
    fun store() = CoordinationStoreFake().apply { session.seed(reservation) }
}
