package com.clau.framoryxsrvmedia.adapter.observability

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContextScope
import com.clau.framoryxsrvmedia.application.message.DispatchContext
import com.clau.framoryxsrvmedia.application.message.OutboxClaim
import com.clau.framoryxsrvmedia.application.message.RelayOutcome
import com.clau.framoryxsrvmedia.application.port.out.DispatchContextProvider
import com.clau.framoryxsrvmedia.application.port.out.OutboxAttemptScope
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import io.micrometer.observation.ObservationRegistry
import io.micrometer.tracing.Tracer
import io.micrometer.tracing.propagation.Propagator
import io.opentelemetry.context.Context
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.TimeUnit

class DurableDispatchContext(
    private val tracer: Tracer,
    private val propagator: Propagator,
    private val observations: ObservationRegistry,
    private val meters: MeterRegistry,
) : DispatchContextProvider, OutboxAttemptScope {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun capture(): DispatchContext {
        val context = checkNotNull(RequestContext.current()) { "A solicitação exige contexto de rastreabilidade ativo." }
        val carrier = mutableMapOf<String, String>()
        tracer.currentSpan()?.context()?.let { span ->
            propagator.inject(span, carrier) { values, key, value -> values?.put(key, value) }
        }
        return DispatchContext(context.correlationId, context.journalId, context.sessionId, carrier["traceparent"], carrier["tracestate"])
    }

    override fun run(claim: OutboxClaim, action: () -> RelayOutcome): RelayOutcome {
        val previousObservation = observations.currentObservationScope
        observations.setCurrentObservationScope(null)
        try {
            Context.root().makeCurrent().use {
                val context = claim.context
                RequestContextScope(RequestContext(UUID.randomUUID().toString(), context.correlationId, context.sessionId, context.journalId)).use {
                    return traceAttempt(claim, action)
                }
            }
        } finally {
            observations.setCurrentObservationScope(previousObservation)
        }
    }

    private fun traceAttempt(claim: OutboxClaim, action: () -> RelayOutcome): RelayOutcome {
        val context = claim.context
        val builder = if (context.traceparent == null) tracer.spanBuilder().setNoParent() else {
            val carrier = mapOf("traceparent" to context.traceparent, "tracestate" to context.tracestate)
            propagator.extract(carrier) { values, key -> values[key] }
        }
        val span = builder.name("outbox.publish")
            .tag("jobId", claim.dispatch.jobId).tag("messageId", claim.dispatch.messageId).start()
        try {
            tracer.withSpan(span).use {
                val started = System.nanoTime()
                try {
                    val outcome = action()
                    finish(claim, outcome.name.lowercase(), started)
                    span.tag("outbox.outcome", outcome.name.lowercase())
                    return outcome
                } catch (failure: Exception) {
                    span.error(failure)
                    finish(claim, "error", started, failure)
                    throw failure
                }
            }
        } finally {
            span.end()
        }
    }

    private fun finish(claim: OutboxClaim, outcome: String, started: Long, failure: Exception? = null) {
        val duration = System.nanoTime() - started
        Timer.builder("framoryx.app.outbox.attempt").tag("outcome", outcome).register(meters).record(duration, TimeUnit.NANOSECONDS)
        val event = when {
            failure != null -> log.atError().setCause(failure)
            outcome == "published" -> log.atInfo()
            else -> log.atWarn()
        }
        event.addKeyValue("event", "outbox.attempt.completed")
            .addKeyValue("event.outcome", outcome)
            .addKeyValue("jobId", claim.dispatch.jobId)
            .addKeyValue("messageId", claim.dispatch.messageId)
            .addKeyValue("duration_ms", duration / 1_000_000.0)
            .log("Tentativa de publicação da outbox encerrada.")
    }
}
