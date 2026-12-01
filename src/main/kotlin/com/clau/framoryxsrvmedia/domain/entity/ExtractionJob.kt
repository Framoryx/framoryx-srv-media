package com.clau.framoryxsrvmedia.domain.entity

import com.clau.framoryxsrvmedia.domain.validation.validateIdentifier
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionOptions
import java.time.Instant

data class ExtractionJob(
    val id: String,
    val videoId: String,
    val requestedBy: String,
    val options: ExtractionOptions,
    val requestedAt: Instant,
) {
    init {
        validateIdentifier(id, "O identificador da extração")
        validateIdentifier(videoId, "O identificador do vídeo")
        validateIdentifier(requestedBy, "O identificador do solicitante")
    }
}
