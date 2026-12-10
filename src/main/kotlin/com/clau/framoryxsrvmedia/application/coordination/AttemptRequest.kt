package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.domain.validation.validateIdentifier

data class AttemptRequest(val jobId: String, val attemptId: String, val executorId: String) {
    init {
        validateIdentifier(jobId, "O identificador da extração")
        validateIdentifier(attemptId, "O identificador da tentativa")
        validateIdentifier(executorId, "O identificador do executor")
    }
}
