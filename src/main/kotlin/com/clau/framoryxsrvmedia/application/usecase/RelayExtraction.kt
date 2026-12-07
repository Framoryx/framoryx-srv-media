package com.clau.framoryxsrvmedia.application.usecase

import com.clau.framoryxsrvmedia.application.exception.MessagePublicationException
import com.clau.framoryxsrvmedia.application.message.OutboxClaim
import com.clau.framoryxsrvmedia.application.message.RelayOutcome
import com.clau.framoryxsrvmedia.application.port.out.ExtractionDispatcher
import com.clau.framoryxsrvmedia.application.port.out.ExtractionOutbox
import com.clau.framoryxsrvmedia.application.port.out.OutboxAttemptScope
import java.time.Duration

class RelayExtraction(
    private val outbox: ExtractionOutbox,
    private val dispatcher: ExtractionDispatcher,
    private val scope: OutboxAttemptScope,
    private val lease: Duration,
    private val retryDelay: Duration,
) {
    init {
        listOf(lease, retryDelay).forEach { duration ->
            require(!duration.isNegative && !duration.isZero && duration.nano % 1_000_000 == 0) {
                "Os prazos do relay devem ser positivos e exatos em milissegundos."
            }
            duration.toMillis()
        }
    }

    fun relayOne(): RelayOutcome {
        val claim = outbox.claim(lease) ?: return RelayOutcome.EMPTY
        return scope.run(claim) { publish(claim) }
    }

    private fun publish(claim: OutboxClaim): RelayOutcome {
        try {
            dispatcher.dispatch(claim.dispatch)
        } catch (failure: MessagePublicationException) {
            return if (outbox.retry(claim, failure.failure, retryDelay)) RelayOutcome.RETRY_SCHEDULED else RelayOutcome.CLAIM_LOST
        }
        return if (outbox.published(claim)) RelayOutcome.PUBLISHED else RelayOutcome.CLAIM_LOST
    }
}
