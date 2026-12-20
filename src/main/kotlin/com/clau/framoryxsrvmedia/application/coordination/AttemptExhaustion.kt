package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation
import com.clau.framoryxsrvmedia.domain.valueobject.FailureReport
import java.time.Instant

internal object AttemptExhaustion {
    const val CODE = "attempts_exhausted"
    const val MESSAGE = "O número máximo de tentativas de execução foi atingido sem resultado aceito."

    fun failure(interrupted: ExecutionReservation, observedAt: Instant): ExecutionFailure =
        ExecutionFailure(FailureReport(interrupted.attempt.jobId, interrupted.attempt.id, CODE, MESSAGE), observedAt)
}
