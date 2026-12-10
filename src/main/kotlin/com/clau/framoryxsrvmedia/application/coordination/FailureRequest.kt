package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.domain.validation.validateIdentifier
import com.clau.framoryxsrvmedia.domain.valueobject.FailureReport

data class FailureRequest(val report: FailureReport, val executorId: String) {
    init { validateIdentifier(executorId, "O identificador do executor") }
}
