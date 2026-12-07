package com.clau.framoryxsrvmedia.application

import com.clau.framoryxsrvmedia.application.exception.VideoNotFoundException
import com.clau.framoryxsrvmedia.application.message.DispatchContext
import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch
import com.clau.framoryxsrvmedia.application.port.out.DispatchContextProvider
import com.clau.framoryxsrvmedia.application.port.out.ExtractionRegistrationStore
import com.clau.framoryxsrvmedia.application.port.out.VideoStore
import com.clau.framoryxsrvmedia.application.usecase.SubmitExtraction
import com.clau.framoryxsrvmedia.domain.DomainFixtures
import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob
import com.clau.framoryxsrvmedia.domain.entity.Video
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class SubmitExtractionTest {
    private val job = DomainFixtures.job
    private val dispatch = ExtractionDispatch("message-1", job.id)
    private val context = DispatchContext("correlation", "journal", "session")

    @Test
    fun `existing video is registered with job dispatch and captured context in one call`() {
        val fixture = Fixture()
        fixture.submit.submit(job, dispatch)
        assertEquals(listOf("video", "context", "register"), fixture.calls)
        assertEquals(Triple(job, dispatch, context), fixture.recorded)
    }

    @Test
    fun `missing video stops before context capture and registration`() {
        val fixture = Fixture(video = null)
        assertFailsWith<VideoNotFoundException> { fixture.submit.submit(job, dispatch) }
        assertEquals(listOf("video"), fixture.calls)
        assertEquals(null, fixture.recorded)
    }

    @Test
    fun `mismatched job stops before any dependency is called`() {
        val fixture = Fixture()
        assertFailsWith<IllegalArgumentException> { fixture.submit.submit(job, dispatch.copy(jobId = "other-job")) }
        assertEquals(emptyList(), fixture.calls)
    }

    @Test
    fun `registration failure is propagated without a second registration attempt`() {
        val failure = IllegalStateException("commit incerto")
        val fixture = Fixture(failure = failure)
        assertSame(failure, assertFailsWith<IllegalStateException> { fixture.submit.submit(job, dispatch) })
        assertEquals(listOf("video", "context", "register"), fixture.calls)
    }

    @Test
    fun `context capture failure prevents registration`() {
        val fixture = Fixture(contextFailure = IllegalStateException("contexto ausente"))
        assertFailsWith<IllegalStateException> { fixture.submit.submit(job, dispatch) }
        assertEquals(listOf("video", "context"), fixture.calls)
        assertEquals(null, fixture.recorded)
    }

    private inner class Fixture(
        private val video: Video? = DomainFixtures.video,
        private val failure: RuntimeException? = null,
        private val contextFailure: RuntimeException? = null,
    ) {
        val calls = mutableListOf<String>()
        var recorded: Triple<ExtractionJob, ExtractionDispatch, DispatchContext>? = null
        val submit = SubmitExtraction(
            object : VideoStore {
                override fun create(video: Video) = error("Não deve criar vídeo")
                override fun findById(id: String): Video? {
                    assertEquals(job.videoId, id)
                    calls += "video"
                    return video
                }
            },
            object : ExtractionRegistrationStore {
                override fun register(job: ExtractionJob, dispatch: ExtractionDispatch, context: DispatchContext) {
                    calls += "register"
                    if (failure != null) throw failure
                    recorded = Triple(job, dispatch, context)
                }
                override fun findJobById(id: String): ExtractionJob? = error("Não deve consultar job")
                override fun findDispatchByMessageId(messageId: String): ExtractionDispatch? = error("Não deve consultar intenção")
            },
            DispatchContextProvider {
                calls += "context"
                if (contextFailure != null) throw contextFailure
                context
            },
        )
    }
}
