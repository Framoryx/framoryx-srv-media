package com.clau.framoryxsrvmedia.adapter.out.broker.config

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties("framoryx.rabbitmq.extraction")
data class ExtractionRabbitMQProperties(
    val queue: String = "framoryx.extraction.requests",
    val exchange: String = "framoryx.extraction",
    val routingKey: String = "extraction.requested",
    val confirmTimeout: Duration = Duration.ofSeconds(10),
) {
    init {
        require(queue.isNotBlank()) { "O nome da fila de extração deve ser informado." }
        require(exchange.isNotBlank()) { "O nome da exchange de extração deve ser informado." }
        require(routingKey.isNotBlank()) { "A routing key de extração deve ser informada." }
        require(confirmTimeout > Duration.ZERO && confirmTimeout <= Duration.ofNanos(Long.MAX_VALUE)) {
            "O prazo de confirmação deve ser positivo e representável em nanossegundos int64."
        }
    }
}
