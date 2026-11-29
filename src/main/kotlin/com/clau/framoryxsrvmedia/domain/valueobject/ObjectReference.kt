package com.clau.framoryxsrvmedia.domain.valueobject

import com.clau.framoryxsrvmedia.domain.validation.requireDomain
data class ObjectReference(
    val bucket: String,
    val key: String,
    val versionId: String? = null,
) {
    init {
        requireDomain(bucket.isNotBlank(), "O bucket deve ser informado.")
        requireDomain(key.isNotBlank(), "A chave do objeto deve ser informada.")
    }
}
