package com.clau.framoryxsrvmedia.application.usecase

import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import com.clau.framoryxsrvmedia.application.coordination.LookupOutcome
import com.clau.framoryxsrvmedia.application.port.out.CoordinationObserver
import com.clau.framoryxsrvmedia.application.port.out.ExecutionCoordinationStore
import com.clau.framoryxsrvmedia.domain.validation.validateIdentifier

class LookupExtraction(private val store: ExecutionCoordinationStore, private val observer: CoordinationObserver) {
    fun lookup(jobId: String): LookupOutcome {
        validateIdentifier(jobId, "O identificador da extração")
        return observer.observe(CoordinationOperation.LOOKUP, jobId) {
            val snapshot = store.snapshot(jobId) ?: return@observe LookupOutcome.NotFound
            snapshot.completion?.let { return@observe LookupOutcome.Completed(it) }
            snapshot.failure?.let { return@observe LookupOutcome.Failed(it) }
            val reservation = snapshot.reservation
            if (reservation == null || !reservation.isActiveAt(snapshot.observedAt)) LookupOutcome.Unassigned
            else LookupOutcome.Active(reservation.attempt.id, reservation.leaseExpiresAt)
        }
    }
}
