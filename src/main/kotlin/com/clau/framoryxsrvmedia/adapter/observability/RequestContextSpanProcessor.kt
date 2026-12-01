package com.clau.framoryxsrvmedia.adapter.observability

import io.opentelemetry.context.Context
import io.opentelemetry.sdk.trace.ReadWriteSpan
import io.opentelemetry.sdk.trace.ReadableSpan
import io.opentelemetry.sdk.trace.SpanProcessor
import org.springframework.stereotype.Component

@Component
class RequestContextSpanProcessor : SpanProcessor {
    override fun onStart(parentContext: Context, span: ReadWriteSpan) {
        RequestContextSpanAttributes.enrich(span)
    }

    override fun isStartRequired() = true

    override fun onEnd(span: ReadableSpan) = Unit

    override fun isEndRequired() = false
}
