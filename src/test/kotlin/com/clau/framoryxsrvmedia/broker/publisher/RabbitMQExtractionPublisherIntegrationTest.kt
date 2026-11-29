package com.clau.framoryxsrvmedia.broker.publisher

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContextScope
import com.clau.framoryxsrvmedia.adapter.observability.IntegrationExecutor
import com.clau.framoryxsrvmedia.adapter.out.broker.config.ExtractionRabbitMQProperties
import com.clau.framoryxsrvmedia.adapter.out.broker.publisher.RabbitMQExtractionPublisher
import com.clau.framoryxsrvmedia.application.exception.MessagePublicationException
import com.clau.framoryxsrvmedia.application.exception.PublicationFailure
import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch
import com.clau.framoryxsrvmedia.application.port.out.ExtractionDispatcher
import io.micrometer.tracing.Tracer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.amqp.core.MessageDeliveryMode
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.rabbitmq.RabbitMQContainer
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@Tag("rabbitmq-integration")
@SpringBootTest
@AutoConfigureTracing(export = true)
@ExtendWith(OutputCaptureExtension::class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RabbitMQExtractionPublisherIntegrationTest {
    @Autowired
    private lateinit var publisher: ExtractionDispatcher

    @Autowired
    private lateinit var template: RabbitTemplate

    @Autowired
    private lateinit var properties: ExtractionRabbitMQProperties

    @Autowired
    private lateinit var mapper: JsonMapper

    @Autowired
    private lateinit var executor: IntegrationExecutor

    @Autowired
    private lateinit var tracer: Tracer

    @Test
    fun `publisher confirms versioned dispatch and propagates native W3C with shared IDs while logs use MDC`(output: CapturedOutput) {
        val parent = tracer.nextSpan().name("dispatch-test").start()
        val context = RequestContext("local-request", "shared-correlation", "shared-session", "shared-journal")
        val request = ExtractionDispatch(UUID.randomUUID().toString(), " opaque job ")
        try {
            tracer.withSpan(parent).use {
                RequestContextScope(context).use {
                    publisher.dispatch(request)
                    assertEquals(parent.context().spanId(), tracer.currentSpan()?.context()?.spanId())
                    assertEquals(context, RequestContext.current())
                }
            }
        } finally {
            parent.end()
        }
        val received = assertNotNull(template.receive(properties.queue, 5_000))
        assertEquals(mapOf("jobId" to request.jobId, "schemaVersion" to 1), mapper.readValue(received.body, Map::class.java))
        val headers = received.messageProperties.headers
        assertEquals("shared-correlation", headers["x-correlation-id"])
        assertEquals("shared-journal", headers["x-journal-id"])
        assertEquals("shared-session", headers["x-session-id"])
        assertFalse(headers.containsKey("X-Request-ID"))
        assertFalse(headers.containsKey("X-Trace-ID"))
        assertEquals(request.messageId, received.messageProperties.messageId)
        assertEquals(MessageDeliveryMode.PERSISTENT, received.messageProperties.receivedDeliveryMode)
        assertEquals("application/json", received.messageProperties.contentType)
        val traceparent = assertNotNull(headers["traceparent"]).toString().split("-")
        assertEquals(parent.context().traceId(), traceparent[1])
        assertNotEquals(parent.context().spanId(), traceparent[2])
        val log = record(output.all, request.messageId, "integration.succeeded")
        assertEquals(parent.context().traceId(), log["traceId"])
        assertNotEquals(parent.context().spanId(), log["spanId"])
        assertNotEquals(log["spanId"], traceparent[2])
        context.mdcValues().forEach { (key, value) -> assertEquals(value, log[key], key) }
        assertEquals(request.jobId, log["context.jobId"])
        assertNull(tracer.currentSpan())
        assertNull(RequestContext.current())
    }

    @Test
    fun `publisher reports real return as failure and executor emits one traced failure log`(output: CapturedOutput) {
        val request = ExtractionDispatch(UUID.randomUUID().toString(), "job-unroutable")
        val noRoute = RabbitMQExtractionPublisher(template, properties.copy(routingKey = "missing.${UUID.randomUUID()}"), mapper, executor)
        val failure = assertFailsWith<MessagePublicationException> { noRoute.dispatch(request) }
        assertEquals(PublicationFailure.UNROUTABLE, failure.failure)
        val log = record(output.all, request.messageId, "integration.failed")
        assertEquals("ERROR", log["level"])
        assertEquals(MessagePublicationException::class.java.name, log["exception.type"])
        assertEquals("UNROUTABLE", log["exception.code"])
        assertNotNull(log["traceId"])
        assertNotNull(log["spanId"])
        assertFalse(log.containsKey("requestId"))
        assertFalse(log.containsKey("sessionId"))
        assertNull(tracer.currentSpan())
    }

    @Test
    fun `republication keeps message identity without claiming broker deduplication`(output: CapturedOutput) {
        val request = ExtractionDispatch(UUID.randomUUID().toString(), "job-repeat")
        publisher.dispatch(request)
        publisher.dispatch(request)
        val first = assertNotNull(template.receive(properties.queue, 5_000))
        val second = assertNotNull(template.receive(properties.queue, 5_000))
        assertEquals(request.messageId, first.messageProperties.messageId)
        assertEquals(request.messageId, second.messageProperties.messageId)
        val logs = records(output.all, request.messageId, "integration.succeeded")
        assertEquals(2, logs.size)
        assertNotEquals(logs[0]["context.publicationId"], logs[1]["context.publicationId"])
    }

    private fun record(output: String, messageId: String, event: String): Map<*, *> =
        records(output, messageId, event).single()

    private fun records(output: String, messageId: String, event: String): List<Map<*, *>> = output.lineSequence()
        .filter { it.startsWith("{") }
        .mapNotNull { runCatching { mapper.readValue(it, Map::class.java) }.getOrNull() }
        .filter { it["context.messageId"] == messageId && it["event"] == event }
        .toList()

    companion object {
        private val topology = "framoryx.publisher.integration.${UUID.randomUUID()}"
        private val broker = RabbitMQContainer("rabbitmq:4.4.1-management-alpine")
            .withAdminUser("integration")
            .withAdminPassword(UUID.randomUUID().toString())
            .withStartupTimeout(Duration.ofMinutes(2))

        @JvmStatic
        @DynamicPropertySource
        fun rabbitProperties(registry: DynamicPropertyRegistry) {
            broker.start()
            registry.add("spring.rabbitmq.host") { broker.host }
            registry.add("spring.rabbitmq.port") { broker.amqpPort }
            registry.add("spring.rabbitmq.username") { broker.adminUsername }
            registry.add("spring.rabbitmq.password") { broker.adminPassword }
            registry.add("spring.rabbitmq.virtual-host") { "/" }
            registry.add("framoryx.rabbitmq.extraction.queue") { "$topology.requests" }
            registry.add("framoryx.rabbitmq.extraction.exchange") { "$topology.exchange" }
        }

        @JvmStatic
        @AfterAll
        fun stopBroker() = broker.stop()
    }
}
