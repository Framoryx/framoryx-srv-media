package com.clau.framoryxsrvmedia.application.port.out

import com.clau.framoryxsrvmedia.application.message.OutboxClaim
import com.clau.framoryxsrvmedia.application.message.RelayOutcome

fun interface OutboxAttemptScope {
    fun run(claim: OutboxClaim, action: () -> RelayOutcome): RelayOutcome
}
