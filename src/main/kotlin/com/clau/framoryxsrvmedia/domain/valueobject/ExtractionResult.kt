package com.clau.framoryxsrvmedia.domain.valueobject

import com.clau.framoryxsrvmedia.domain.validation.requireDomain
import com.clau.framoryxsrvmedia.domain.validation.validateIdentifier
import java.time.Duration

data class ExtractionResult(
    val jobId: String,
    val videoId: String,
    val attemptId: String,
    val archive: ObjectReference,
    val frameCount: Long,
    val archiveSizeBytes: Long,
    val processingDuration: Duration,
) {
    init {
        validateIdentifier(jobId, "O identificador da extração")
        validateIdentifier(videoId, "O identificador do vídeo")
        validateIdentifier(attemptId, "O identificador da tentativa")
        requireDomain(frameCount > 0, "A quantidade de frames deve ser positiva.")
        requireDomain(archiveSizeBytes > 0, "O tamanho do ZIP deve ser positivo.")
        requireDomain(!processingDuration.isNegative, "A duração do processamento não pode ser negativa.")
    }
}
