package com.clau.framoryxsrvmedia.adapter.out.persistence

import com.clau.framoryxsrvmedia.application.coordination.ExecutionSnapshot
import com.clau.framoryxsrvmedia.application.port.out.ExecutionCoordinationStore
import com.clau.framoryxsrvmedia.application.port.out.LockedExtraction
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionSynchronizationManager

class PostgresExecutionCoordinationStore(private val jdbc: JdbcClient, private val database: DatabaseExecutor) : ExecutionCoordinationStore {
    override fun <T : Any> withJob(jobId: String, action: (LockedExtraction) -> T): T? {
        requireIndependentOperation(jobId)
        return database.transaction("coordinate-extraction", context = mapOf("jobId" to jobId)) {
            val locked = jdbc.sql("""
                SELECT job.*, video.source_bucket, video.source_key, video.source_version_id
                FROM extraction_jobs job JOIN media_videos video ON video.id = job.video_id
                WHERE job.id = :job FOR UPDATE OF job
            """.trimIndent()).param("job", jobId).query { row, _ ->
                val segments = jdbc.sql("SELECT * FROM extraction_segments WHERE job_id = :job ORDER BY position")
                    .param("job", jobId).query { segment, _ -> MediaRowMapping.segment(segment) }.list()
                Triple(MediaRowMapping.job(row, segments),
                    ObjectReference(row.getString("source_bucket"), row.getString("source_key"), row.getString("source_version_id")),
                    row.getString("current_attempt_id"))
            }.optional().orElse(null) ?: return@transaction null
            val now = jdbc.sql("SELECT clock_timestamp() AS observed_at")
                .query { row, _ -> row.getTimestamp("observed_at").toInstant() }.single()
            val (job, source, currentId) = locked
            PostgresLockedExtraction(jdbc, job, source, now, currentId).use(action)
        }
    }

    override fun snapshot(jobId: String): ExecutionSnapshot? {
        requireIndependentOperation(jobId)
        return database.read("lookup-extraction", context = mapOf("jobId" to jobId)) {
            jdbc.sql("""
                SELECT reservation.*, reservation.id AS reservation_id, clock_timestamp() AS observed_at,
                    accepted.kind AS accepted_kind,
                    accepted.job_id AS accepted_job_id,
                    accepted.attempt_id AS accepted_attempt_id,
                    accepted.recorded_at AS accepted_recorded_at,
                    accepted.result_video_id AS accepted_result_video_id,
                    accepted.archive_bucket AS accepted_archive_bucket,
                    accepted.archive_key AS accepted_archive_key,
                    accepted.archive_version_id AS accepted_archive_version_id,
                    accepted.frame_count AS accepted_frame_count,
                    accepted.archive_size_bytes AS accepted_archive_size_bytes,
                    accepted.duration_seconds AS accepted_duration_seconds,
                    accepted.duration_nanos AS accepted_duration_nanos,
                    terminal.kind AS terminal_kind, terminal.job_id AS terminal_job_id, terminal.attempt_id AS terminal_attempt_id,
                    terminal.recorded_at AS terminal_recorded_at, terminal.failure_code AS terminal_failure_code, terminal.failure_message AS terminal_failure_message
                FROM extraction_jobs job
                LEFT JOIN execution_reservations reservation
                    ON reservation.job_id = job.id AND reservation.id = job.current_attempt_id
                LEFT JOIN execution_outcomes accepted ON accepted.job_id = job.id AND accepted.kind = 'completed'
                LEFT JOIN execution_outcomes terminal ON terminal.job_id = job.id AND terminal.attempt_id = job.current_attempt_id
                WHERE job.id = :job
            """.trimIndent()).param("job", jobId).query { row, _ ->
                ExecutionSnapshot(if (row.getString("reservation_id") == null) null else ExecutionRowMapping.reservation(row),
                    row.getTimestamp("observed_at").toInstant(), ExecutionRowMapping.completion(row, "accepted_"), ExecutionRowMapping.failure(row, "terminal_"))
            }.optional().orElse(null)
        }
    }

    private fun requireIndependentOperation(jobId: String) {
        PostgresText.validate(jobId)
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "A coordenação exige execução fora de uma transação existente."
        }
    }
}
