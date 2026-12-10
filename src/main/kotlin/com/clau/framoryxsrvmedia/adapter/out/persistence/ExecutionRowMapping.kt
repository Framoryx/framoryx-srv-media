package com.clau.framoryxsrvmedia.adapter.out.persistence

import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation
import com.clau.framoryxsrvmedia.domain.entity.ExtractionAttempt
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import com.clau.framoryxsrvmedia.domain.entity.ExecutionCompletion
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionResult
import com.clau.framoryxsrvmedia.domain.valueobject.FailureReport
import java.time.Duration
import java.sql.ResultSet

internal object ExecutionRowMapping {
    fun reservation(row: ResultSet): ExecutionReservation = ExecutionReservation(
        attempt = ExtractionAttempt(row.getString("reservation_id"), row.getString("job_id"), row.getTimestamp("created_at").toInstant()),
        acquisitionKey = row.getString("acquisition_key"),
        executorId = row.getString("executor_id"),
        source = ObjectReference(row.getString("source_bucket"), row.getString("source_key"), row.getString("source_version_id")),
        destination = ObjectReference(row.getString("destination_bucket"), row.getString("destination_key"), row.getString("destination_version_id")),
        leaseExpiresAt = row.getTimestamp("lease_expires_at").toInstant(),
    )

    fun completion(row: ResultSet, prefix: String = ""): ExecutionCompletion? {
        if (row.getString("${prefix}kind") != "completed") return null
        return ExecutionCompletion(ExtractionResult(
            row.getString("${prefix}job_id"), row.getString("${prefix}result_video_id"), row.getString("${prefix}attempt_id"),
            ObjectReference(row.getString("${prefix}archive_bucket"), row.getString("${prefix}archive_key"), row.getString("${prefix}archive_version_id")),
            row.getLong("${prefix}frame_count"), row.getLong("${prefix}archive_size_bytes"),
            Duration.ofSeconds(row.getLong("${prefix}duration_seconds"), row.getLong("${prefix}duration_nanos")),
        ), row.getTimestamp("${prefix}recorded_at").toInstant())
    }

    fun failure(row: ResultSet, prefix: String = ""): ExecutionFailure? {
        if (row.getString("${prefix}kind") != "failed") return null
        return ExecutionFailure(FailureReport(row.getString("${prefix}job_id"), row.getString("${prefix}attempt_id"),
            row.getString("${prefix}failure_code"), row.getString("${prefix}failure_message")), row.getTimestamp("${prefix}recorded_at").toInstant())
    }
}
