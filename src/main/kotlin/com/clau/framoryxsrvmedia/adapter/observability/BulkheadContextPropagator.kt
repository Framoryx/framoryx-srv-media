package com.clau.framoryxsrvmedia.adapter.observability

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContextScope
import io.github.resilience4j.core.ContextPropagator
import io.micrometer.context.ContextSnapshot
import io.micrometer.context.ContextSnapshotFactory
import java.util.Optional
import java.util.function.Consumer
import java.util.function.Supplier

class BulkheadContextPropagator(
    private val factory: ContextSnapshotFactory,
) : ContextPropagator<BulkheadContextPropagator.CapturedContext> {
    private val scopes = ThreadLocal<ArrayDeque<AutoCloseable>>()

    override fun retrieve(): Supplier<Optional<CapturedContext>> = Supplier {
        Optional.of(CapturedContext(RequestContext.current(), factory.captureAll()))
    }

    override fun copy(): Consumer<Optional<CapturedContext>> = Consumer { captured ->
        captured.ifPresent { context ->
            val tracing = context.snapshot.setThreadLocals()
            val request = try {
                RequestContextScope(context.request)
            } catch (failure: Throwable) {
                tracing.close()
                throw failure
            }
            val active = scopes.get() ?: ArrayDeque<AutoCloseable>().also(scopes::set)
            active.addLast(AutoCloseable {
                try {
                    request.close()
                } finally {
                    tracing.close()
                }
            })
        }
    }

    override fun clear(): Consumer<Optional<CapturedContext>> = Consumer { captured ->
        if (captured.isPresent) {
            scopes.get()?.let { active ->
                try {
                    active.removeLast().close()
                } finally {
                    if (active.isEmpty()) scopes.remove()
                }
            }
        }
    }

    data class CapturedContext(val request: RequestContext?, val snapshot: ContextSnapshot)
}
