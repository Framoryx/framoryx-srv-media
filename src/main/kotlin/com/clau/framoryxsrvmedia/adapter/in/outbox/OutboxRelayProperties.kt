package com.clau.framoryxsrvmedia.adapter.`in`.outbox

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties("framoryx.outbox")
data class OutboxRelayProperties(
    val enabled: Boolean = false,
    val pollInterval: Duration = Duration.ofSeconds(1),
    val claimDuration: Duration = Duration.ofSeconds(30),
    val retryDelay: Duration = Duration.ofSeconds(5),
) {
    init {
        listOf(pollInterval, claimDuration, retryDelay).forEach { duration ->
            require(!duration.isNegative && !duration.isZero && duration.nano % 1_000_000 == 0) {
                "Os prazos da outbox devem ser positivos e exatos em milissegundos."
            }
            duration.toMillis()
        }
    }
}
