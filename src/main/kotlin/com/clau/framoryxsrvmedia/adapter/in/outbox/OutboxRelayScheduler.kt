package com.clau.framoryxsrvmedia.adapter.`in`.outbox

import com.clau.framoryxsrvmedia.application.usecase.RelayExtraction
import org.springframework.scheduling.annotation.Scheduled

class OutboxRelayScheduler(private val relay: RelayExtraction) {
    @Scheduled(fixedDelayString = "\${framoryx.outbox.poll-interval:1s}")
    fun publishNext() {
        relay.relayOne()
    }
}
