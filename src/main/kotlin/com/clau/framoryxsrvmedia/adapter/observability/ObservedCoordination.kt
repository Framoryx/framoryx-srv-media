package com.clau.framoryxsrvmedia.adapter.observability

import com.clau.framoryxsrvmedia.application.coordination.AcquisitionOutcome
import com.clau.framoryxsrvmedia.application.coordination.AttemptExhaustion
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOutcome
import com.clau.framoryxsrvmedia.application.coordination.TransitionOutcome
import com.clau.framoryxsrvmedia.application.coordination.LookupOutcome
import com.clau.framoryxsrvmedia.application.port.out.CoordinationObserver
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import io.micrometer.tracing.Tracer
import org.slf4j.LoggerFactory
import java.util.concurrent.TimeUnit

class ObservedCoordination(private val tracer: Tracer, private val meters: MeterRegistry) : CoordinationObserver {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun <T : CoordinationOutcome> observe(operation: CoordinationOperation, jobId: String, action: () -> T): T {
        val name = operation.name.lowercase()
        val span = tracer.nextSpan().name("coordination.$name").tag("jobId", jobId).start()
        val started = System.nanoTime()
        try {
            return tracer.withSpan(span).use {
                try {
                    action().also { result ->
                        span.tag("coordination.outcome", result.kind.name.lowercase())
                        failureOf(result)?.let { span.tag("coordination.failure", it.classification()) }
                        completed(name, jobId, result, started)
                    }
                } catch (failure: Exception) {
                    span.error(failure)
                    failed(name, jobId, started, failure)
                    throw failure
                }
            }
        } finally {
            span.end()
        }
    }

    private fun completed(operation: String, jobId: String, result: CoordinationOutcome, started: Long) {
        val outcome = result.kind.name.lowercase()
        recordDuration(operation, outcome, started)
        val event = log.atInfo().addKeyValue("event", "coordination.completed")
            .addKeyValue("event.outcome", outcome).addKeyValue("coordination.operation", operation)
            .addKeyValue("jobId", jobId).addKeyValue("duration_ms", elapsedMillis(started))
        val rejection = when (result) {
            is AcquisitionOutcome.Rejected -> result.rejection
            is TransitionOutcome.Rejected -> result.rejection
            else -> null
        }
        if (rejection != null) event.addKeyValue("coordination.code", rejection.code)
        val attemptId = when (result) {
            is AcquisitionOutcome.Assigned -> result.reservation.attempt.id
            is LookupOutcome.Active -> result.attemptId
            is AcquisitionOutcome.Completed -> result.completion.result.attemptId
            is LookupOutcome.Completed -> result.completion.result.attemptId
            is TransitionOutcome.Renewed -> result.reservation.attempt.id
            is TransitionOutcome.Completed -> result.completion.result.attemptId
            else -> failureOf(result)?.report?.attemptId
        }
        if (attemptId != null) event.addKeyValue("attemptId", attemptId)
        failureOf(result)?.let { event.addKeyValue("coordination.failure", it.classification()) }
        event.log("Operação de coordenação concluída.")
    }

    private fun failureOf(result: CoordinationOutcome): ExecutionFailure? = when (result) {
        is AcquisitionOutcome.Failed -> result.failure
        is LookupOutcome.Failed -> result.failure
        is TransitionOutcome.Failed -> result.failure
        else -> null
    }

    private fun ExecutionFailure.classification(): String =
        if (report.code == AttemptExhaustion.CODE) AttemptExhaustion.CODE else REPORTED_FAILURE

    private fun failed(operation: String, jobId: String, started: Long, failure: Exception) {
        recordDuration(operation, "error", started)
        log.atError().setCause(failure).addKeyValue("event", "coordination.failed")
            .addKeyValue("event.outcome", "error").addKeyValue("coordination.operation", operation)
            .addKeyValue("jobId", jobId).addKeyValue("duration_ms", elapsedMillis(started))
            .log("Falha na operação de coordenação.")
    }

    private fun recordDuration(operation: String, outcome: String, started: Long) {
        Timer.builder("framoryx.app.coordination.operation").tag("operation", operation).tag("outcome", outcome)
            .register(meters).record(System.nanoTime() - started, TimeUnit.NANOSECONDS)
    }

    private fun elapsedMillis(started: Long) = (System.nanoTime() - started) / 1_000_000.0

    private companion object {
        const val REPORTED_FAILURE = "reported"
    }
}
