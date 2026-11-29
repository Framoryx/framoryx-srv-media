package com.clau.framoryxsrvmedia.adapter.out.broker.config

import org.springframework.amqp.core.BindingBuilder
import org.springframework.amqp.core.Declarables
import org.springframework.amqp.core.DirectExchange
import org.springframework.amqp.core.QueueBuilder
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ExtractionRabbitMQProperties::class)
class RabbitMQConfig {
    @Bean
    fun extractionTopology(properties: ExtractionRabbitMQProperties): Declarables {
        val queue = QueueBuilder.durable(properties.queue).build()
        val exchange = DirectExchange(properties.exchange, true, false)
        val binding = BindingBuilder.bind(queue).to(exchange).with(properties.routingKey)
        return Declarables(queue, exchange, binding)
    }
}
