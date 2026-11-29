package com.clau.framoryxsrvmedia.adapter.out.broker.config

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("framoryx.rabbitmq.extraction")
data class ExtractionRabbitMQProperties(
    val queue: String = "framoryx.extraction.requests",
    val exchange: String = "framoryx.extraction",
    val routingKey: String = "extraction.requested",
) {
    init {
        require(queue.isNotBlank()) { "O nome da fila de extração deve ser informado." }
        require(exchange.isNotBlank()) { "O nome da exchange de extração deve ser informado." }
        require(routingKey.isNotBlank()) { "A routing key de extração deve ser informada." }
    }
}
