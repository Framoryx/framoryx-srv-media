package com.clau.framoryxsrvmedia.application.usecase

import com.clau.framoryxsrvmedia.application.exception.VideoNotFoundException
import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch
import com.clau.framoryxsrvmedia.application.port.out.DispatchContextProvider
import com.clau.framoryxsrvmedia.application.port.out.ExtractionRegistrationStore
import com.clau.framoryxsrvmedia.application.port.out.VideoStore
import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob

class SubmitExtraction(
    private val videos: VideoStore,
    private val registrations: ExtractionRegistrationStore,
    private val contexts: DispatchContextProvider,
) {
    fun submit(job: ExtractionJob, dispatch: ExtractionDispatch) {
        require(job.id == dispatch.jobId) { "A intenção de despacho não pertence à extração." }
        if (videos.findById(job.videoId) == null) throw VideoNotFoundException()
        registrations.register(job, dispatch, contexts.capture())
    }
}
