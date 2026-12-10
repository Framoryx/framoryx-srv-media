package com.clau.framoryxsrvmedia.domain.entity

import com.clau.framoryxsrvmedia.domain.validation.requireDomain
import com.clau.framoryxsrvmedia.domain.validation.validateIdentifier
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import java.time.Instant

data class ExecutionReservation(
    val attempt: ExtractionAttempt,
    val acquisitionKey: String,
    val executorId: String,
    val source: ObjectReference,
    val destination: ObjectReference,
    val leaseExpiresAt: Instant,
) {
    init {
        validateIdentifier(acquisitionKey, "A chave de aquisição")
        validateIdentifier(executorId, "O identificador do executor")
        requireDomain(leaseExpiresAt > attempt.createdAt, "A reserva deve terminar após sua criação.")
        requireDomain(source.bucket != destination.bucket || source.key != destination.key,
            "O destino do ZIP deve ser diferente do vídeo original.")
    }

    fun isActiveAt(now: Instant): Boolean = now < leaseExpiresAt
}
