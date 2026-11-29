package com.clau.framoryxsrvmedia.broker

import com.clau.framoryxsrvmedia.adapter.out.broker.config.ExtractionRabbitMQProperties
import com.clau.framoryxsrvmedia.adapter.out.broker.config.RabbitMQConfig
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import org.springframework.amqp.core.Message
import org.springframework.amqp.rabbit.connection.CorrelationData
import org.springframework.amqp.rabbit.core.RabbitAdmin
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.rabbitmq.autoconfigure.RabbitAutoConfiguration
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.assertj.AssertableApplicationContext
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.testcontainers.rabbitmq.RabbitMQContainer
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("rabbitmq-integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(45)
class RabbitMQIntegrationTest {
    private val broker = RabbitMQContainer("rabbitmq:4.4.1-management-alpine")
        .withAdminUser("integration")
        .withAdminPassword(UUID.randomUUID().toString())
        .withStartupTimeout(Duration.ofMinutes(2))

    @BeforeAll
    fun startBroker() = broker.start()

    @AfterAll
    fun stopBroker() = broker.stop()

    @Test
    fun `configured topology is declared on the real broker and can be redeclared with its durable attributes`() {
        withBroker { context, properties ->
            val admin = context.getBean(RabbitAdmin::class.java)
            assertNotNull(admin.getQueueInfo(properties.queue))
            context.getBean(RabbitTemplate::class.java).execute<Unit> { channel ->
                assertEquals(properties.queue, channel.queueDeclarePassive(properties.queue).queue)
                channel.exchangeDeclarePassive(properties.exchange)
                channel.queueDeclare(properties.queue, true, false, false, null)
                channel.exchangeDeclare(properties.exchange, "direct", true, false, null)
                Unit
            }
            admin.initialize()
            assertEquals(0, assertNotNull(admin.getQueueInfo(properties.queue)).messageCount)
        }
    }

    @Test
    fun `routed publication is confirmed and arrives unchanged at the configured queue`() {
        withBroker { context, properties ->
            val template = context.getBean(RabbitTemplate::class.java)
            val body = "{\"probe\":\"${UUID.randomUUID()}\"}".toByteArray(Charsets.UTF_8)
            val correlation = CorrelationData(UUID.randomUUID().toString())
            template.send(properties.exchange, properties.routingKey, Message(body), correlation)
            assertTrue(correlation.future.get(10, TimeUnit.SECONDS).ack())
            assertNull(correlation.returned)
            val received = assertNotNull(template.receive(properties.queue, 5_000))
            assertContentEquals(body, received.body)
            assertEquals(0, assertNotNull(context.getBean(RabbitAdmin::class.java).getQueueInfo(properties.queue)).messageCount)
        }
    }

    @Test
    fun `mandatory unroutable publication is returned even when the broker acknowledges the publish`() {
        withBroker { context, properties ->
            val template = context.getBean(RabbitTemplate::class.java)
            val body = "Mensagem técnica sem rota".toByteArray(Charsets.UTF_8)
            val routingKey = "unroutable.${UUID.randomUUID()}"
            val correlation = CorrelationData(UUID.randomUUID().toString())
            template.send(properties.exchange, routingKey, Message(body), correlation)
            assertTrue(correlation.future.get(10, TimeUnit.SECONDS).ack())
            val returned = assertNotNull(correlation.returned)
            assertEquals(312, returned.replyCode)
            assertEquals("NO_ROUTE", returned.replyText)
            assertEquals(properties.exchange, returned.exchange)
            assertEquals(routingKey, returned.routingKey)
            assertContentEquals(body, returned.message.body)
            assertEquals(0, assertNotNull(context.getBean(RabbitAdmin::class.java).getQueueInfo(properties.queue)).messageCount)
        }
    }

    private fun withBroker(test: (AssertableApplicationContext, ExtractionRabbitMQProperties) -> Unit) {
        val name = "framoryx.integration.${UUID.randomUUID()}"
        ApplicationContextRunner()
            .withInitializer(ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(RabbitAutoConfiguration::class.java))
            .withUserConfiguration(RabbitMQConfig::class.java)
            .withPropertyValues(
                "spring.rabbitmq.host=${broker.host}",
                "spring.rabbitmq.port=${broker.amqpPort}",
                "spring.rabbitmq.username=${broker.adminUsername}",
                "spring.rabbitmq.password=${broker.adminPassword}",
                "spring.rabbitmq.virtual-host=/",
                "framoryx.rabbitmq.extraction.queue=$name.requests",
                "framoryx.rabbitmq.extraction.exchange=$name.exchange",
                "framoryx.rabbitmq.extraction.routing-key=$name.requested",
            ).run { context ->
                assertNull(context.startupFailure)
                context.getBean(RabbitAdmin::class.java).initialize()
                test(context, context.getBean(ExtractionRabbitMQProperties::class.java))
            }
    }
}
