package com.clau.framoryxsrvmedia.application.port.out

import com.clau.framoryxsrvmedia.application.exception.PublicationFailure
import com.clau.framoryxsrvmedia.application.message.OutboxClaim
import java.time.Duration

interface ExtractionOutbox {
    fun claim(lease: Duration): OutboxClaim?
    fun published(claim: OutboxClaim): Boolean
    fun retry(claim: OutboxClaim, failure: PublicationFailure, delay: Duration): Boolean
}
