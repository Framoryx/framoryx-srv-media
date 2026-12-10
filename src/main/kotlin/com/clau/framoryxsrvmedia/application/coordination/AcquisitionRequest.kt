package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.domain.validation.validateIdentifier

data class AcquisitionRequest(val jobId: String, val acquisitionKey: String, val executorId: String) {
    init {
        validateIdentifier(jobId, "O identificador da extração")
        validateIdentifier(acquisitionKey, "A chave de aquisição")
        validateIdentifier(executorId, "O identificador do executor")
    }
}
