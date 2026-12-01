package com.clau.framoryxsrvmedia.adapter.observability

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContextScope
import io.micrometer.context.ContextSnapshotFactory
import org.springframework.core.task.TaskDecorator
import org.springframework.core.task.support.ContextPropagatingTaskDecorator

class RequestContextTaskDecorator(
    factory: ContextSnapshotFactory,
) : TaskDecorator {
    private val tracing = ContextPropagatingTaskDecorator(factory)

    override fun decorate(runnable: Runnable): Runnable {
        val context = RequestContext.current()
        return tracing.decorate {
            RequestContextScope(context).use { runnable.run() }
        }
    }
}
