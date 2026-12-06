package com.clau.framoryxsrvmedia.application.port.out

import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch
import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob

interface ExtractionRegistrationStore {
    fun register(job: ExtractionJob, dispatch: ExtractionDispatch)
    fun findJobById(id: String): ExtractionJob?
    fun findDispatchByMessageId(messageId: String): ExtractionDispatch?
}
