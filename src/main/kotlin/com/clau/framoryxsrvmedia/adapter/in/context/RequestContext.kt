package com.clau.framoryxsrvmedia.adapter.`in`.context

import org.slf4j.MDC

data class RequestContext(
    val requestId: String,
    val correlationId: String,
    val sessionId: String,
    val journalId: String,
) {
    fun mdcValues(): Map<String, String> = mapOf(
        "requestId" to requestId,
        "correlationId" to correlationId,
        "sessionId" to sessionId,
        "journalId" to journalId,
    )

    companion object {
        val mdcKeys = listOf("requestId", "correlationId", "sessionId", "journalId")

        fun current(): RequestContext? {
            val values = mdcKeys.associateWith { MDC.get(it) ?: return null }
            return RequestContext(
                requestId = values.getValue("requestId"),
                correlationId = values.getValue("correlationId"),
                sessionId = values.getValue("sessionId"),
                journalId = values.getValue("journalId"),
            )
        }
    }
}
