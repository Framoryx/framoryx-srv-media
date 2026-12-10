package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation
import com.clau.framoryxsrvmedia.domain.entity.ExecutionCompletion
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import java.time.Instant

data class ExecutionSnapshot(val reservation: ExecutionReservation?, val observedAt: Instant,
    val completion: ExecutionCompletion? = null, val failure: ExecutionFailure? = null)
