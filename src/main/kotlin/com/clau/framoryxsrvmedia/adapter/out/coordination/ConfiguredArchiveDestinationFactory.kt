package com.clau.framoryxsrvmedia.adapter.out.coordination

import com.clau.framoryxsrvmedia.application.port.out.ArchiveDestinationFactory
import com.clau.framoryxsrvmedia.domain.entity.ExtractionAttempt
import com.clau.framoryxsrvmedia.domain.validation.validateIdentifier
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference

class ConfiguredArchiveDestinationFactory(private val bucket: String, private val keyPrefix: String) : ArchiveDestinationFactory {
    init {
        validateIdentifier(bucket, "O bucket de arquivos")
    }

    override fun create(attempt: ExtractionAttempt): ObjectReference = ObjectReference(bucket, "$keyPrefix${attempt.id}.zip")
}
