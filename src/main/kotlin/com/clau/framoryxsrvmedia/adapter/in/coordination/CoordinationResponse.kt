package com.clau.framoryxsrvmedia.adapter.`in`.coordination

import com.clau.framoryxsrvmedia.application.coordination.AcquisitionOutcome
import com.clau.framoryxsrvmedia.application.coordination.LookupOutcome
import com.clau.framoryxsrvmedia.application.coordination.TransitionOutcome
import com.clau.framoryxsrvmedia.domain.entity.ExecutionCompletion
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionOptions
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionResult
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import java.time.Instant

internal typealias CoordinationResponse = ResponseEntity<Map<String, Any>>

internal fun AcquisitionOutcome.response(): CoordinationResponse = when (this) {
    is AcquisitionOutcome.Assigned -> success(mapOf(
        "kind" to "active",
        "job" to mapOf(
            "jobId" to job.id,
            "attemptId" to reservation.attempt.id,
            "source" to mapOf("videoId" to job.videoId, "object" to reservation.source.fields()),
            "options" to job.options.fields(),
        ),
        "destination" to reservation.destination.fields(),
        "leaseExpiresAt" to reservation.leaseExpiresAt.timestamp(),
    ))
    is AcquisitionOutcome.Completed -> completion.response()
    is AcquisitionOutcome.Failed -> failure.terminalResponse()
    is AcquisitionOutcome.Rejected -> rejection.problem().response()
}

internal fun LookupOutcome.response(jobId: String): CoordinationResponse = when (this) {
    is LookupOutcome.Active -> active(jobId, attemptId, leaseExpiresAt)
    is LookupOutcome.Completed -> completion.response()
    is LookupOutcome.Failed -> failure.terminalResponse()
    LookupOutcome.Unassigned -> success(mapOf("kind" to "unassigned", "jobId" to jobId))
    LookupOutcome.NotFound -> CoordinationProblem.JOB_NOT_FOUND.response()
}

internal fun TransitionOutcome.response(): CoordinationResponse = when (this) {
    is TransitionOutcome.Renewed -> active(reservation.attempt.jobId, reservation.attempt.id, reservation.leaseExpiresAt)
    is TransitionOutcome.Completed -> completion.response()
    is TransitionOutcome.Failed -> failure.response()
    is TransitionOutcome.Rejected -> rejection.problem().response()
}

private fun active(jobId: String, attemptId: String, expiresAt: Instant) = success(mapOf(
    "kind" to "active", "jobId" to jobId, "attemptId" to attemptId, "leaseExpiresAt" to expiresAt.timestamp(),
))

private fun ExecutionCompletion.response() = success(mapOf(
    "kind" to "completed", "result" to result.fields(), "completedAt" to completedAt.timestamp(),
))

private fun ExecutionFailure.response() = success(fields())

private fun ExecutionFailure.terminalResponse() = success(mapOf("kind" to "failed") + fields())

private fun ExecutionFailure.fields(): Map<String, Any> = mapOf(
    "jobId" to report.jobId, "attemptId" to report.attemptId,
    "failure" to mapOf("code" to report.code, "message" to report.message), "recordedAt" to recordedAt.timestamp(),
)

private fun ObjectReference.fields(): Map<String, String> = buildMap {
    put("bucket", bucket)
    put("key", key)
    versionId?.let { put("versionId", it) }
}

private fun ExtractionResult.fields() = mapOf(
    "jobId" to jobId, "videoId" to videoId, "attemptId" to attemptId, "archive" to archive.fields(),
    "frameCount" to frameCount, "archiveSizeBytes" to archiveSizeBytes, "processingDurationNs" to processingDuration.toNanos(),
)

private fun ExtractionOptions.fields() = mapOf(
    "mode" to mode.name.lowercase(), "imageFormat" to imageFormat.name.lowercase(),
    "frameIntervalNs" to frameInterval.toNanos(),
    "segments" to segments.map { mapOf("startNs" to it.start.toNanos(), "endNs" to it.end.toNanos()) },
)

private fun Instant.timestamp(): String = toString().also {
    check(it[0].isDigit()) { "O ano do instante não pode ser representado pelo contrato." }
}

private fun success(body: Map<String, Any>): CoordinationResponse = ResponseEntity.ok()
    .cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_JSON).body(body)
