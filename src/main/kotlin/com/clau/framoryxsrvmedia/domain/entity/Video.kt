package com.clau.framoryxsrvmedia.domain.entity

import com.clau.framoryxsrvmedia.domain.policy.RetentionPolicy
import com.clau.framoryxsrvmedia.domain.validation.validateIdentifier
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import java.time.Duration
import java.time.Instant

data class Video(
    val id: String,
    val ownerId: String,
    val source: ObjectReference,
    val uploadedAt: Instant,
    val retention: Duration = RetentionPolicy.defaultVideo,
) {
    init {
        validateIdentifier(id, "O identificador do vídeo")
        validateIdentifier(ownerId, "O identificador do proprietário")
        RetentionPolicy.validateVideo(retention)
    }

    val expiresAt: Instant = uploadedAt.plus(retention)
}
