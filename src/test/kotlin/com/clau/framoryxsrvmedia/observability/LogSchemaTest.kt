package com.clau.framoryxsrvmedia.observability

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.LoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxy
import com.clau.framoryxsrvmedia.adapter.observability.FramoryxLogFormatter
import org.junit.jupiter.api.Test
import org.slf4j.event.KeyValuePair
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LogSchemaTest {
    private val formatter = FramoryxLogFormatter(MockEnvironment().withProperty("spring.application.name", "schema-service"))
    private val mapper = JsonMapper.builder().build()
    private val identifiers = listOf("traceId", "spanId", "requestId", "correlationId", "journalId", "sessionId")

    @Test
    fun `canonical fields and active MDC cannot be replaced by log arguments`() {
        val event = event(identifiers.associateWith { "trusted-$it" } + ("service.name" to "forged-mdc")).apply {
            (identifiers + listOf("@timestamp", "level", "message", "service.name", "schema.version", "logger_name", "thread_name", "time", "msg", "service")).forEach {
                addKeyValuePair(KeyValuePair(it, "forged"))
            }
            addKeyValuePair(KeyValuePair("event", "schema.checked"))
            addKeyValuePair(KeyValuePair("duration_ms", 12L))
            addKeyValuePair(KeyValuePair("http.status_code", 200))
        }
        val encoded = formatter.format(event)
        val record = record(encoded)
        assertEquals("schema-service", record["service.name"])
        assertEquals("INFO", record["level"])
        assertEquals("Mensagem estruturada.", record["message"])
        assertEquals(1, record["schema.version"])
        assertEquals("schema.checked", record["event"])
        assertEquals(12, record["duration_ms"])
        assertEquals(200, record["http.status_code"])
        Instant.parse(record["@timestamp"] as String)
        identifiers.forEach {
            assertEquals("trusted-$it", record[it])
            assertEquals(1, Regex("\"$it\":").findAll(encoded).count())
        }
        listOf("time", "msg", "service").forEach { assertFalse(it in record) }
    }

    @Test
    fun `startup omits absent identifiers and supplies a stable fallback event`() {
        val event = event().apply {
            identifiers.forEach { addKeyValuePair(KeyValuePair(it, "invented")) }
            addKeyValuePair(KeyValuePair("event", " "))
            addKeyValuePair(KeyValuePair("exception.type", "forged"))
            addKeyValuePair(KeyValuePair("stack_trace", "forged"))
        }
        val record = record(formatter.format(event))
        identifiers.forEach { assertFalse(it in record) }
        assertEquals("application.log", record["event"])
        assertFalse("exception.type" in record)
        assertFalse("stack_trace" in record)
    }

    @Test
    fun `throwables provide actual type message and stack without changing the JSON line boundary`() {
        val failure = IllegalStateException("Falha com quebra\nde linha e \"aspas\".")
        val event = event(level = Level.ERROR, message = "Mensagem com\nquebra e caracteres 😀.").apply {
            addKeyValuePair(KeyValuePair("exception.type", "forged"))
            addKeyValuePair(KeyValuePair("exception.message", "forged"))
            setThrowableProxy(ThrowableProxy(failure))
        }
        val encoded = formatter.format(event)
        val record = record(encoded)
        assertEquals(1, encoded.lineSequence().count { it.isNotEmpty() })
        assertEquals(event.message, record["message"])
        assertEquals(failure.javaClass.name, record["exception.type"])
        assertEquals(failure.message, record["exception.message"])
        assertTrue((record["stack_trace"] as String).contains("IllegalStateException"))
        val withoutMessage = event().apply {
            addKeyValuePair(KeyValuePair("exception.message", "forged"))
            setThrowableProxy(ThrowableProxy(IllegalStateException()))
        }
        assertFalse("exception.message" in record(formatter.format(withoutMessage)))
    }

    @Test
    fun `concurrent formatting never shares operation identifiers`() {
        Executors.newFixedThreadPool(4).use { pool ->
            (1..40).map { index -> pool.submit(Callable {
                val event = event(mapOf("requestId" to "request-$index", "correlationId" to "journey-$index"))
                val record = record(formatter.format(event))
                assertEquals("request-$index", record["requestId"])
                assertEquals("journey-$index", record["correlationId"])
                assertNotNull(record["@timestamp"])
            }) }.forEach { it.get(5, TimeUnit.SECONDS) }
        }
    }

    private fun event(context: Map<String, String> = emptyMap(), level: Level = Level.INFO, message: String = "Mensagem estruturada.") = LoggingEvent().apply {
        this.level = level
        this.message = message
        loggerName = "schema-probe"
        threadName = "schema-thread"
        timeStamp = 1730000000000L
        mdcPropertyMap = context
    }

    private fun record(encoded: String): Map<*, *> = mapper.readValue(encoded, Map::class.java)
}
