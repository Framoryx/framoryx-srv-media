package com.clau.framoryxsrvmedia.adapter.observability

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import io.opentelemetry.api.trace.Span

object RequestContextSpanAttributes {
    fun enrich(span: Span, context: RequestContext? = RequestContext.current()) {
        if (!span.isRecording || context == null) return
        context.mdcValues().forEach { (key, value) ->
            if (value.isNotBlank() && value.none(Char::isISOControl)) span.setAttribute(key, value)
        }
    }
}
