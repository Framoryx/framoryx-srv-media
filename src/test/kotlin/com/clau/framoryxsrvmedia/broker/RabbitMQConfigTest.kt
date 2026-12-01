package com.clau.framoryxsrvmedia.broker

import com.clau.framoryxsrvmedia.adapter.out.broker.config.ExtractionRabbitMQProperties
import com.clau.framoryxsrvmedia.adapter.out.broker.config.RabbitMQConfig
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.amqp.core.Binding
import org.springframework.amqp.core.Declarables
import org.springframework.amqp.core.DirectExchange
import org.springframework.amqp.core.Message
import org.springframework.amqp.core.Queue
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory
import org.springframework.amqp.rabbit.core.RabbitAdmin
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.rabbitmq.autoconfigure.RabbitAutoConfiguration
import org.springframework.boot.rabbitmq.autoconfigure.RabbitProperties
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RabbitMQConfigTest {
    private val runner = ApplicationContextRunner()
        .withInitializer(ConfigDataApplicationContextInitializer())
        .withConfiguration(AutoConfigurations.of(RabbitAutoConfiguration::class.java))
        .withUserConfiguration(RabbitMQConfig::class.java)

    @Test
    fun `application configuration binds durable direct topology and native publishing options without a broker`() {
        runner.run { context ->
            assertNull(context.startupFailure)
            val topology = context.getBean(Declarables::class.java)
            val queue = topology.getDeclarablesByType(Queue::class.java).single()
            val exchange = topology.getDeclarablesByType(DirectExchange::class.java).single()
            val binding = topology.getDeclarablesByType(Binding::class.java).single()
            assertEquals("framoryx.extraction.requests", queue.name)
            assertTrue(queue.isDurable)
            assertFalse(queue.isExclusive)
            assertFalse(queue.isAutoDelete)
            assertEquals("framoryx.extraction", exchange.name)
            assertTrue(exchange.isDurable)
            assertFalse(exchange.isAutoDelete)
            assertEquals(queue.name, binding.destination)
            assertEquals(exchange.name, binding.exchange)
            assertEquals("extraction.requested", binding.routingKey)
            assertTrue(queue.arguments.isEmpty())

            val factory = context.getBean(CachingConnectionFactory::class.java)
            assertTrue(factory.isPublisherConfirms)
            assertFalse(factory.isSimplePublisherConfirms)
            assertTrue(factory.isPublisherReturns)
            val template = context.getBean(RabbitTemplate::class.java)
            assertSame(factory, template.connectionFactory)
            assertEquals(true, template.isMandatoryFor(Message(byteArrayOf())))
            assertEquals(1, context.getBeansOfType(RabbitTemplate::class.java).size)
            assertEquals(1, context.getBeansOfType(RabbitAdmin::class.java).size)
            val properties = context.getBean(RabbitProperties::class.java)
            assertEquals("localhost", properties.host)
            assertEquals(5672, properties.port)
            assertTrue(properties.template.isObservationEnabled)
            assertTrue(properties.listener.simple.isObservationEnabled)
        }
    }

    @Test
    fun `external properties override connection and topology together`() {
        runner.withPropertyValues(
            "spring.rabbitmq.host=broker.internal",
            "spring.rabbitmq.port=5678",
            "spring.rabbitmq.virtual-host=/media",
            "framoryx.rabbitmq.extraction.queue=custom.requests",
            "framoryx.rabbitmq.extraction.exchange=custom.exchange",
            "framoryx.rabbitmq.extraction.routing-key=custom.requested",
        ).run { context ->
            assertNull(context.startupFailure)
            val properties = context.getBean(ExtractionRabbitMQProperties::class.java)
            assertEquals("custom.requests", properties.queue)
            val topology = context.getBean(Declarables::class.java)
            val binding = topology.getDeclarablesByType(Binding::class.java).single()
            assertEquals("custom.requests", binding.destination)
            assertEquals("custom.exchange", binding.exchange)
            assertEquals("custom.requested", binding.routingKey)
            val connection = context.getBean(CachingConnectionFactory::class.java)
            assertEquals("broker.internal", connection.host)
            assertEquals(5678, connection.port)
            assertEquals("/media", connection.virtualHost)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["queue", "exchange", "routing-key"])
    fun `blank topology names fail at startup`(property: String) {
        runner.withPropertyValues("framoryx.rabbitmq.extraction.$property= ").run { context ->
            val failure = assertNotNull(context.startupFailure)
            val root = generateSequence(failure) { it.cause }.last()
            assertTrue(root is IllegalArgumentException)
            assertTrue(root.message.orEmpty().isNotBlank())
        }
    }
}
