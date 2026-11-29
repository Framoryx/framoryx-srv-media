package com.clau.framoryxsrvmedia.domain.entity

import com.clau.framoryxsrvmedia.domain.policy.RetentionPolicy
import com.clau.framoryxsrvmedia.domain.validation.requireDomain
import com.clau.framoryxsrvmedia.domain.validation.validateIdentifier
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionResult
import java.time.Duration
import java.time.Instant

class ZipArchive private constructor(
    val id: String,
    val ownerId: String,
    val result: ExtractionResult,
    val availableAt: Instant,
    val retention: Duration,
) {
    val jobId: String get() = result.jobId
    val videoId: String get() = result.videoId
    val attemptId: String get() = result.attemptId
    val expiresAt: Instant = availableAt.plus(retention)

    companion object {
        fun create(
            id: String,
            job: ExtractionJob,
            attempt: ExtractionAttempt,
            result: ExtractionResult,
            availableAt: Instant,
            retention: Duration = RetentionPolicy.defaultArchive,
        ): ZipArchive {
            validateIdentifier(id, "O identificador do ZIP")
            requireDomain(attempt.jobId == job.id, "A tentativa não pertence à extração.")
            requireDomain(result.jobId == job.id, "O resultado não pertence à extração.")
            requireDomain(result.videoId == job.videoId, "O resultado não pertence ao vídeo da extração.")
            requireDomain(result.attemptId == attempt.id, "O resultado não pertence à tentativa.")
            RetentionPolicy.validateArchive(retention)
            return ZipArchive(id, job.requestedBy, result, availableAt, retention)
        }
    }
}
