package com.clau.framoryxsrvmedia.application.port.out

import com.clau.framoryxsrvmedia.domain.entity.ExtractionAttempt
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference

fun interface ArchiveDestinationFactory {
    fun create(attempt: ExtractionAttempt): ObjectReference
}
