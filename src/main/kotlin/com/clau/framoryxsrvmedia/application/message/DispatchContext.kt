package com.clau.framoryxsrvmedia.application.message

data class DispatchContext(
    val correlationId: String,
    val journalId: String,
    val sessionId: String,
    val traceparent: String? = null,
    val tracestate: String? = null,
) {
    init {
        require(listOf(correlationId, journalId, sessionId).all { value ->
            value.isNotBlank() && value.none { it.isISOControl() }
        }) { "O contexto de despacho exige identificadores válidos." }
        require(traceparent == null || (
            traceparent.matches(Regex("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}")) &&
                traceparent.substring(3, 35) != "0".repeat(32) &&
                traceparent.substring(36, 52) != "0".repeat(16)
            )) { "O contexto de trace do despacho é inválido." }
        require(tracestate == null || (traceparent != null && tracestate.isNotBlank() &&
            tracestate.length <= 512 && tracestate.all { it.code in 32..126 })) {
            "O estado do trace do despacho é inválido."
        }
    }
}
