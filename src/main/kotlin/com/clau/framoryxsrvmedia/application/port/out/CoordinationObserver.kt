package com.clau.framoryxsrvmedia.application.port.out

import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOutcome

interface CoordinationObserver {
    fun <T : CoordinationOutcome> observe(operation: CoordinationOperation, jobId: String, action: () -> T): T
}
