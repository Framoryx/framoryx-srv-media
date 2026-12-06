package com.clau.framoryxsrvmedia.adapter.observability

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import org.springframework.boot.json.JsonWriter
import org.springframework.boot.logging.structured.StructuredLogFormatter
import org.springframework.core.env.Environment

class FramoryxLogFormatter(environment: Environment) : StructuredLogFormatter<ILoggingEvent> {
    private val service = environment.getProperty("spring.application.name", "framoryx-srv-media")
    private val identifiers = setOf("traceId", "spanId", "correlationId", "requestId", "journalId", "sessionId")
    private val reserved = identifiers + setOf(
        "@timestamp", "level", "message", "service.name", "schema.version", "logger_name", "thread_name",
        "time", "msg", "service", "@version", "level_value", "exception.type", "exception.message", "stack_trace",
    )
    private val writer = JsonWriter.of<Map<String, Any>> { it.addMapEntries<Map<String, Any>, String, Any> { values -> values } }.withNewLineAtEnd()

    override fun format(event: ILoggingEvent): String {
        val fields = linkedMapOf<String, Any>(
            "@timestamp" to event.instant.toString(),
            "level" to event.level.levelStr,
            "message" to event.formattedMessage.orEmpty(),
            "service.name" to service,
            "schema.version" to 1,
            "logger_name" to event.loggerName.orEmpty(),
            "thread_name" to event.threadName.orEmpty(),
            "event" to "application.log",
        )
        event.keyValuePairs?.forEach { pair ->
            val value = pair.value ?: return@forEach
            if (!pair.key.isNullOrBlank() && pair.key !in reserved && (pair.key != "event" || value is String && value.isNotBlank())) {
                fields[pair.key] = value
            }
        }
        identifiers.forEach { key ->
            event.mdcPropertyMap[key]?.takeIf(String::isNotBlank)?.let { fields[key] = it }
        }
        event.throwableProxy?.let {
            fields["exception.type"] = it.className
            it.message?.let { message -> fields["exception.message"] = message }
            fields["stack_trace"] = ThrowableProxyUtil.asString(it)
        }
        return writer.writeToString(fields)
    }
}
