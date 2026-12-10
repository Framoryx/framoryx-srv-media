package com.clau.framoryxsrvmedia.application.usecase

import com.clau.framoryxsrvmedia.application.coordination.CoordinationRejection
import com.clau.framoryxsrvmedia.application.coordination.AttemptRequest
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import com.clau.framoryxsrvmedia.application.coordination.TransitionOutcome
import com.clau.framoryxsrvmedia.application.coordination.validatedLeaseDuration
import com.clau.framoryxsrvmedia.application.port.out.CoordinationObserver
import com.clau.framoryxsrvmedia.application.port.out.ExecutionCoordinationStore
import java.time.Duration

class RenewExtraction(store: ExecutionCoordinationStore, observer: CoordinationObserver, leaseDuration: Duration) {
    private val transitions = AttemptTransitions(store, observer)
    private val duration = validatedLeaseDuration(leaseDuration)

    fun renew(request: AttemptRequest): TransitionOutcome = transitions.run(CoordinationOperation.RENEW, request) { session, reservation ->
        if (!session.isCurrent(reservation)) return@run TransitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE)
        val expiry = maxOf(reservation.leaseExpiresAt, session.observedAt.plus(duration))
        session.renew(expiry)
        TransitionOutcome.Renewed(reservation.copy(leaseExpiresAt = expiry))
    }
}
