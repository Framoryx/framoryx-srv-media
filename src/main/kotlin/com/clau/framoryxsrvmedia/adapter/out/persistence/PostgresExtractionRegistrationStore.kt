package com.clau.framoryxsrvmedia.adapter.out.persistence

import com.clau.framoryxsrvmedia.application.message.DispatchContext
import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch
import com.clau.framoryxsrvmedia.application.port.out.ExtractionRegistrationStore
import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob
import com.clau.framoryxsrvmedia.domain.enums.ExtractionMode
import com.clau.framoryxsrvmedia.domain.enums.ImageFormat
import org.springframework.jdbc.core.simple.JdbcClient

class PostgresExtractionRegistrationStore(
    private val jdbc: JdbcClient,
    private val database: DatabaseExecutor,
) : ExtractionRegistrationStore {
    override fun register(job: ExtractionJob, dispatch: ExtractionDispatch, context: DispatchContext) {
        require(job.id == dispatch.jobId) { "A intenção de despacho não pertence à extração." }
        PostgresText.validate(job.id, job.videoId, job.requestedBy, dispatch.messageId, context.correlationId, context.journalId, context.sessionId, context.traceparent, context.tracestate)
        require(dispatch.messageId.toByteArray(Charsets.UTF_8).size <= 255) { "O identificador da mensagem excede o limite técnico AMQP de 255 bytes." }
        database.write("register-extraction") {
            insertJob(job)
            insertSegments(job)
            jdbc.sql("""
                INSERT INTO extraction_dispatch_intents
                    (message_id, job_id, created_at_seconds, created_at_nanos, context_version,
                     correlation_id, journal_id, session_id, traceparent, tracestate)
                VALUES (:message, :job, :seconds, :nanos, 1, :correlation, :journal, :session, :parent, :state)
            """.trimIndent()).params(mapOf(
                "message" to dispatch.messageId, "job" to job.id,
                "seconds" to job.requestedAt.epochSecond, "nanos" to job.requestedAt.nano,
                "correlation" to context.correlationId, "journal" to context.journalId, "session" to context.sessionId,
                "parent" to context.traceparent, "state" to context.tracestate,
            )).update()
        }
    }

    override fun findJobById(id: String): ExtractionJob? {
        PostgresText.validate(id)
        return database.read("find-extraction") {
            jdbc.sql("SELECT * FROM extraction_jobs WHERE id = :id").param("id", id).query { row, _ ->
                val segments = jdbc.sql("SELECT * FROM extraction_segments WHERE job_id = :id ORDER BY position")
                    .param("id", id).query { segment, _ -> MediaRowMapping.segment(segment) }.list()
                MediaRowMapping.job(row, segments)
            }.optional().orElse(null)
        }
    }

    override fun findDispatchByMessageId(messageId: String): ExtractionDispatch? {
        PostgresText.validate(messageId)
        return database.execute("find-dispatch") {
            jdbc.sql("SELECT message_id, job_id FROM extraction_dispatch_intents WHERE message_id = :message")
                .param("message", messageId).query { row, _ -> ExtractionDispatch(row.getString("message_id"), row.getString("job_id")) }
                .optional().orElse(null)
        }
    }

    private fun insertJob(job: ExtractionJob) {
        jdbc.sql("""
            INSERT INTO extraction_jobs
            (id, video_id, requested_by, requested_at_seconds, requested_at_nanos,
             mode, image_format, frame_interval_seconds, frame_interval_nanos)
            VALUES (:id, :video, :requester, :seconds, :nanos, :mode, :format, :interval, :intervalNanos)
        """.trimIndent()).params(mapOf(
            "id" to job.id, "video" to job.videoId, "requester" to job.requestedBy,
            "seconds" to job.requestedAt.epochSecond, "nanos" to job.requestedAt.nano,
            "mode" to when (job.options.mode) { ExtractionMode.SAMPLING -> "sampling"; ExtractionMode.ALL_FRAMES -> "all_frames" },
            "format" to when (job.options.imageFormat) { ImageFormat.PNG -> "png"; ImageFormat.JPEG -> "jpeg" },
            "interval" to job.options.frameInterval.seconds, "intervalNanos" to job.options.frameInterval.nano,
        )).update()
    }

    private fun insertSegments(job: ExtractionJob) {
        job.options.segments.forEachIndexed { index, segment ->
            jdbc.sql("""
                INSERT INTO extraction_segments (job_id, position, start_seconds, start_nanos, end_seconds, end_nanos)
                VALUES (:job, :position, :start, :startNanos, :end, :endNanos)
            """.trimIndent()).params(mapOf(
                "job" to job.id, "position" to index, "start" to segment.start.seconds,
                "startNanos" to segment.start.nano, "end" to segment.end.seconds, "endNanos" to segment.end.nano,
            )).update()
        }
    }
}
