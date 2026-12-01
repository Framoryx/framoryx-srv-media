package com.clau.framoryxsrvmedia.domain.entity

import com.clau.framoryxsrvmedia.domain.validation.validateIdentifier
import java.time.Instant

data class ExtractionAttempt(
    val id: String,
    val jobId: String,
    val createdAt: Instant,
) {
    init {
        validateIdentifier(id, "O identificador da tentativa")
        validateIdentifier(jobId, "O identificador da extração")
    }
}
