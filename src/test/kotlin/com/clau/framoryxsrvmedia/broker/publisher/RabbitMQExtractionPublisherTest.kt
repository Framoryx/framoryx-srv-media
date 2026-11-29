package com.clau.framoryxsrvmedia.broker.publisher

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContextScope
import com.clau.framoryxsrvmedia.adapter.observability.IntegrationExecutor
import com.clau.framoryxsrvmedia.adapter.out.broker.config.ExtractionRabbitMQProperties
import com.clau.framoryxsrvmedia.adapter.out.broker.publisher.RabbitMQExtractionPublisher
import com.clau.framoryxsrvmedia.application.exception.MessagePublicationException
import com.clau.framoryxsrvmedia.application.exception.PublicationFailure
import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch
import io.micrometer.tracing.Tracer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.amqp.AmqpConnectException
import org.springframework.amqp.core.Message
import org.springframework.amqp.core.MessageDeliveryMode
import org.springframework.amqp.core.ReturnedMessage
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory
import org.springframework.amqp.rabbit.connection.CorrelationData
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.slf4j.MDC
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.time.Duration
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RabbitMQExtractionPublisherTest {
    private val template = StubRabbitTemplate()
    private val mapper = JsonMapper.builder().build()

    @AfterEach
    fun cleanUp() {
        Thread.interrupted()
        MDC.clear()
        (template.connectionFactory as CachingConnectionFactory).destroy()
    }

    @Test
    fun `dispatch writes versioned persistent JSON and shares only allowed custom headers`() {
        val publisher = publisher()
        val request = ExtractionDispatch("stable-message", " opaque job ")
        RequestContextScope(RequestContext("local-request", "correlation", "session", "journal")).use {
            MDC.put("traceId", "native-trace")
            MDC.put("spanId", "native-span")
            publisher.dispatch(request)
        }
        val sent = template.sent.single()
        assertEquals("framoryx.extraction", sent.exchange)
        assertEquals("extraction.requested", sent.routingKey)
        assertEquals(mapOf("jobId" to " opaque job ", "schemaVersion" to 1), mapper.readValue(sent.message.body, Map::class.java))
        assertEquals("stable-message", sent.message.messageProperties.messageId)
        assertEquals("framoryx.extraction.requested.v1", sent.message.messageProperties.type)
        assertEquals("application/json", sent.message.messageProperties.contentType)
        assertEquals("UTF-8", sent.message.messageProperties.contentEncoding)
        assertEquals(MessageDeliveryMode.PERSISTENT, sent.message.messageProperties.deliveryMode)
        assertEquals(mapOf("x-correlation-id" to "correlation", "x-journal-id" to "journal", "x-session-id" to "session"), sent.message.messageProperties.headers)
        assertFalse(mapper.readTree(sent.message.body).has("traceId"))
        assertFalse(sent.message.messageProperties.headers.containsKey("X-Request-ID"))
    }

    @Test
    fun `republication preserves logical identity but has a unique transport correlation and no leaked headers`() {
        val publisher = publisher()
        val request = ExtractionDispatch("stable", "job")
        RequestContextScope(RequestContext("request", "correlation", "session", "journal")).use { publisher.dispatch(request) }
        publisher.dispatch(request)
        assertEquals(listOf("stable", "stable"), template.sent.map { it.message.messageProperties.messageId })
        assertNotEquals(template.sent[0].correlation.id, template.sent[1].correlation.id)
        assertTrue(template.sent[1].message.messageProperties.headers.isEmpty())
    }

    @Test
    fun `returned message is not success even if the broker confirms the publish`() {
        template.onSend = { correlation, message ->
            correlation.setReturned(ReturnedMessage(message, 312, "NO_ROUTE", "exchange", "missing"))
            correlation.future.complete(CorrelationData.Confirm(true, null))
        }
        val failure = assertFailsWith<MessagePublicationException> { publisher().dispatch(request()) }
        assertEquals(PublicationFailure.UNROUTABLE, failure.failure)
        assertEquals(1, template.sent.size)
    }

    @Test
    fun `negative confirm is classified without automatic retry`() {
        template.onSend = { correlation, _ -> correlation.future.complete(CorrelationData.Confirm(false, "Rejected")) }
        val failure = assertFailsWith<MessagePublicationException> { publisher().dispatch(request()) }
        assertEquals(PublicationFailure.REJECTED, failure.failure)
        assertEquals(1, template.sent.size)
    }

    @Test
    fun `observed return is preserved when the broker confirmation times out`() {
        template.onSend = { correlation, message ->
            correlation.setReturned(ReturnedMessage(message, 312, "NO_ROUTE", "exchange", "missing"))
        }
        val failure = assertFailsWith<MessagePublicationException> {
            publisher(ExtractionRabbitMQProperties(confirmTimeout = Duration.ofMillis(1))).dispatch(request())
        }
        assertEquals(PublicationFailure.UNROUTABLE, failure.failure)
        assertEquals(1, template.sent.size)
    }

    @Test
    fun `schema whitespace agrees with Kotlin for every BMP character and accepts published FEFF`() {
        val schema = mapper.readTree(Files.readString(Path.of("docs/contracts/extraction-requested-v1.schema.json")))
        val pattern = Regex(schema["properties"]["jobId"]["pattern"].asString())
        assertFalse(pattern.containsMatchIn(""))
        for (codePoint in 0..0xffff) {
            val value = codePoint.toChar().toString()
            assertEquals(value.isNotBlank(), pattern.containsMatchIn(value), "U+${codePoint.toString(16)}")
        }
        val jobId = "\uFEFF"
        publisher().dispatch(ExtractionDispatch("unicode-message", jobId))
        val body = mapper.readTree(template.sent.single().message.body)
        assertEquals(jobId, body["jobId"].asString())
        assertTrue(pattern.containsMatchIn(body["jobId"].asString()))
    }

    @Test
    fun `missing confirmation is uncertain and not retried`() {
        template.onSend = { _, _ -> }
        val failure = assertFailsWith<MessagePublicationException> {
            publisher(ExtractionRabbitMQProperties(confirmTimeout = Duration.ofMillis(1))).dispatch(request())
        }
        assertEquals(PublicationFailure.UNKNOWN, failure.failure)
        assertEquals(1, template.sent.size)
    }

    @Test
    fun `failed confirmation retains its original cause and uncertain outcome`() {
        val cause = IOException("Conexão encerrada")
        template.onSend = { correlation, _ -> correlation.future.completeExceptionally(cause) }
        val failure = assertFailsWith<MessagePublicationException> { publisher().dispatch(request()) }
        assertEquals(PublicationFailure.UNKNOWN, failure.failure)
        assertSame(cause, failure.cause)
    }

    @Test
    fun `connection exception is uncertain rather than proof that nothing was sent`() {
        val cause = AmqpConnectException(IOException("Conexão indisponível"))
        template.onSend = { _, _ -> throw cause }
        val failure = assertFailsWith<MessagePublicationException> { publisher().dispatch(request()) }
        assertEquals(PublicationFailure.UNKNOWN, failure.failure)
        assertSame(cause, failure.cause)
        assertEquals(1, template.sent.size)
    }

    @Test
    fun `interrupted confirmation restores interrupt status and reports uncertainty`() {
        template.onSend = { _, _ -> }
        try {
            Thread.currentThread().interrupt()
            val failure = assertFailsWith<MessagePublicationException> { publisher().dispatch(request()) }
            assertEquals(PublicationFailure.UNKNOWN, failure.failure)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `invalid AMQP short string is rejected before sending and UTF8 byte limit is respected`() {
        val failure = assertFailsWith<MessagePublicationException> {
            publisher().dispatch(ExtractionDispatch("é".repeat(128), "job"))
        }
        assertEquals(PublicationFailure.NOT_SENT, failure.failure)
        assertTrue(template.sent.isEmpty())
        publisher().dispatch(ExtractionDispatch("é".repeat(127) + "a", "job"))
        assertEquals(1, template.sent.size)
    }

    @Test
    fun `publisher refuses a template that cannot return unroutable messages`() {
        template.setMandatory(false)
        val failure = assertFailsWith<MessagePublicationException> { publisher().dispatch(request()) }
        assertEquals(PublicationFailure.NOT_SENT, failure.failure)
        assertTrue(template.sent.isEmpty())
    }

    @Test
    fun `publisher requires confirms and returns rather than silently weakening its success condition`() {
        val connection = template.connectionFactory as CachingConnectionFactory
        connection.setPublisherReturns(false)
        assertFailsWith<IllegalArgumentException> { publisher() }
        connection.setPublisherReturns(true)
        connection.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.SIMPLE)
        assertFailsWith<IllegalArgumentException> { publisher() }
    }

    @Test
    fun `dispatch requires nonblank logical identifiers without imposing UUID format`() {
        assertFailsWith<IllegalArgumentException> { ExtractionDispatch(" ", "job") }
        assertFailsWith<IllegalArgumentException> { ExtractionDispatch("message", " ") }
        assertEquals(" message ", ExtractionDispatch(" message ", " job ").messageId)
        assertFailsWith<IllegalArgumentException> { ExtractionRabbitMQProperties(confirmTimeout = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { ExtractionRabbitMQProperties(confirmTimeout = Duration.ofNanos(-1)) }
    }

    private fun publisher(properties: ExtractionRabbitMQProperties = ExtractionRabbitMQProperties()) =
        RabbitMQExtractionPublisher(template, properties, mapper, IntegrationExecutor(Tracer.NOOP))

    private fun request() = ExtractionDispatch("message", "job")
}

private class StubRabbitTemplate : RabbitTemplate(
    CachingConnectionFactory().apply {
        setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED)
        setPublisherReturns(true)
    },
) {
    val sent = mutableListOf<SentMessage>()
    var onSend: (CorrelationData, Message) -> Unit = { correlation, _ ->
        correlation.future.complete(CorrelationData.Confirm(true, null))
    }

    init {
        setMandatory(true)
    }

    override fun send(exchange: String?, routingKey: String?, message: Message, correlationData: CorrelationData?) {
        val correlation = requireNotNull(correlationData)
        sent.add(SentMessage(requireNotNull(exchange), requireNotNull(routingKey), message, correlation))
        onSend(correlation, message)
    }
}

private data class SentMessage(
    val exchange: String,
    val routingKey: String,
    val message: Message,
    val correlation: CorrelationData,
)
