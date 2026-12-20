package com.clau.framoryxsrvmedia.application.port.out

import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob
import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation
import com.clau.framoryxsrvmedia.domain.entity.ExecutionCompletion
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import java.time.Instant

interface LockedExtraction {
    val job: ExtractionJob
    val source: ObjectReference
    val observedAt: Instant
    val currentReservation: ExecutionReservation?
    val completion: ExecutionCompletion?
    val attemptCount: Int
    fun acquisition(key: String): ExecutionReservation?
    fun attempt(attemptId: String): ExecutionReservation?
    fun failure(attemptId: String): ExecutionFailure?
    fun reserve(reservation: ExecutionReservation)
    fun renew(leaseExpiresAt: Instant)
    fun complete(completion: ExecutionCompletion)
    fun fail(failure: ExecutionFailure)
    fun recover(replacement: ExecutionReservation)
    fun exhaust(failure: ExecutionFailure)
}
