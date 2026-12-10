package com.clau.framoryxsrvmedia.domain.valueobject

import com.clau.framoryxsrvmedia.domain.validation.requireDomain
import com.clau.framoryxsrvmedia.domain.validation.validateIdentifier

data class FailureReport(val jobId: String, val attemptId: String, val code: String, val message: String) {
    init {
        validateIdentifier(jobId, "O identificador da extração")
        validateIdentifier(attemptId, "O identificador da tentativa")
        validateIdentifier(code, "O código da falha")
        requireDomain(message.isNotEmpty(), "A mensagem da falha deve ser informada.")
    }
}
