package com.clau.framoryxsrvmedia.adapter.observability

import com.clau.framoryxsrvmedia.application.exception.IntegrationException
import io.micrometer.tracing.Tracer
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import org.springframework.stereotype.Component

@Component
class IntegrationExecutor(private val tracer: Tracer) {
    private val log = LoggerFactory.getLogger(IntegrationExecutor::class.java)

    fun <T> execute(
        system: String,
        operation: String,
        context: Map<String, String> = emptyMap(),
        successLevel: Level = Level.INFO,
        action: () -> T,
    ): T {
        val metadata = context.toMap()
        val span = tracer.nextSpan().name("$system.$operation").start()
        val startedAt = System.nanoTime()

        fun record(level: Level, event: String, message: String, failure: Throwable? = null, terminal: Boolean = false) {
            val entry = log.atLevel(level)
                .addKeyValue("event", event)
                .addKeyValue("integration.system", system)
                .addKeyValue("integration.operation", operation)
            metadata.forEach { (key, value) -> entry.addKeyValue("context.$key", value) }
            if (terminal) {
                entry.addKeyValue("duration_ms", (System.nanoTime() - startedAt) / 1_000_000)
                    .addKeyValue("event.outcome", if (failure == null) "success" else "failure")
            }
            if (failure != null) {
                entry.addKeyValue("exception.type", failure.javaClass.name).setCause(failure)
            }
            if (failure is IntegrationException) entry.addKeyValue("exception.code", failure.code)
            entry.log(message)
        }

        try {
            return tracer.withSpan(span).use {
                record(Level.DEBUG, "integration.started", "Integração iniciada.")
                try {
                    action().also {
                        record(successLevel, "integration.succeeded", "Integração concluída.", terminal = true)
                    }
                } catch (ex: Throwable) {
                    span.error(ex)
                    record(Level.ERROR, "integration.failed", "Falha na integração.", ex, terminal = true)
                    throw ex
                }
            }
        } finally {
            span.end()
        }
    }
}
