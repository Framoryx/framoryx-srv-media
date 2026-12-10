package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.domain.validation.validateIdentifier
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionResult

data class CompletionRequest(val result: ExtractionResult, val executorId: String) {
    init { validateIdentifier(executorId, "O identificador do executor") }
}
