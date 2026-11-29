package com.clau.framoryxsrvmedia.adapter.observability

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext

object RequestContextHeaders {
    fun current(): Map<String, String> = RequestContext.current()?.let { context ->
        mapOf(
            "x-correlation-id" to context.correlationId,
            "x-journal-id" to context.journalId,
            "x-session-id" to context.sessionId,
        )
    }.orEmpty()
}
