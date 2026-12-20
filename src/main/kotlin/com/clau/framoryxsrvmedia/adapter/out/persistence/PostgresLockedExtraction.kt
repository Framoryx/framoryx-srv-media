package com.clau.framoryxsrvmedia.adapter.out.persistence

import com.clau.framoryxsrvmedia.application.port.out.LockedExtraction
import com.clau.framoryxsrvmedia.domain.entity.ExecutionCompletion
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation
import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Instant
import java.time.ZoneOffset

internal class PostgresLockedExtraction(
    private val jdbc: JdbcClient,
    private val storedJob: ExtractionJob,
    private val storedSource: ObjectReference,
    private val storedObservedAt: Instant,
    private var currentId: String?,
) : LockedExtraction, AutoCloseable {
    private val owner = Thread.currentThread()
    private var active = true
    private val transaction = object : TransactionSynchronization {}

    init {
        TransactionSynchronizationManager.registerSynchronization(transaction)
    }

    override val job: ExtractionJob get() = guarded { storedJob }
    override val source: ObjectReference get() = guarded { storedSource }
    override val observedAt: Instant get() = guarded { storedObservedAt }
    override val currentReservation: ExecutionReservation? get() = guarded {
        currentId?.let { find("id", it) }
    }

    override fun acquisition(key: String): ExecutionReservation? = guarded {
        PostgresText.validate(key)
        find("acquisition_key", key)
    }

    override val completion: ExecutionCompletion? get() = guarded {
        jdbc.sql("SELECT * FROM execution_outcomes WHERE job_id = :job AND kind = 'completed'")
            .param("job", storedJob.id).query { row, _ -> ExecutionRowMapping.completion(row)!! }.optional().orElse(null)
    }

    override val attemptCount: Int get() = guarded {
        jdbc.sql("SELECT count(*) FROM execution_reservations WHERE job_id = :job")
            .param("job", storedJob.id).query(Int::class.java).single()
    }

    override fun attempt(attemptId: String): ExecutionReservation? = guarded {
        PostgresText.validate(attemptId)
        find("id", attemptId)
    }

    override fun failure(attemptId: String): ExecutionFailure? = guarded {
        PostgresText.validate(attemptId)
        jdbc.sql("SELECT * FROM execution_outcomes WHERE job_id = :job AND attempt_id = :attempt AND kind = 'failed'")
            .param("job", storedJob.id).param("attempt", attemptId)
            .query { row, _ -> ExecutionRowMapping.failure(row)!! }.optional().orElse(null)
    }

    override fun renew(leaseExpiresAt: Instant) = guarded {
        val reservation = mutableReservation()
        require(leaseExpiresAt >= reservation.leaseExpiresAt) { "A renovação não pode reduzir o prazo da reserva." }
        check(jdbc.sql("UPDATE execution_reservations SET lease_expires_at = :expires WHERE id = :attempt AND job_id = :job")
            .param("expires", leaseExpiresAt.atOffset(ZoneOffset.UTC)).param("attempt", reservation.attempt.id)
            .param("job", storedJob.id).update() == 1) { "A reserva não foi encontrada." }
    }

    override fun complete(completion: ExecutionCompletion) = guarded {
        val reservation = mutableReservation()
        val result = completion.result
        require(result.jobId == storedJob.id && result.videoId == storedJob.videoId && result.attemptId == reservation.attempt.id) {
            "O resultado não pertence à extração e tentativa atuais."
        }
        require(result.archive.bucket == reservation.destination.bucket && result.archive.key == reservation.destination.key &&
            (reservation.destination.versionId.isNullOrEmpty() || result.archive.versionId == reservation.destination.versionId)) { "O destino do resultado diverge da reserva." }
        require(completion.completedAt == storedObservedAt) { "A conclusão deve usar o relógio da transação." }
        PostgresText.validate(result.jobId, result.videoId, result.attemptId, result.archive.bucket, result.archive.key, result.archive.versionId)
        jdbc.sql("""
            INSERT INTO execution_outcomes (attempt_id, job_id, kind, recorded_at, result_video_id,
                archive_bucket, archive_key, archive_version_id, frame_count, archive_size_bytes, duration_seconds, duration_nanos)
            VALUES (:attempt, :job, 'completed', :recorded, :video, :bucket, :key, :version, :frames, :bytes, :seconds, :nanos)
        """.trimIndent()).params(mapOf("attempt" to result.attemptId, "job" to result.jobId,
            "recorded" to completion.completedAt.atOffset(ZoneOffset.UTC), "video" to result.videoId,
            "bucket" to result.archive.bucket, "key" to result.archive.key, "version" to result.archive.versionId,
            "frames" to result.frameCount, "bytes" to result.archiveSizeBytes,
            "seconds" to result.processingDuration.seconds, "nanos" to result.processingDuration.nano)).update()
        Unit
    }

    override fun fail(failure: ExecutionFailure) = guarded {
        insertFailure(mutableReservation(), failure)
    }

    override fun exhaust(failure: ExecutionFailure) = guarded {
        insertFailure(interruptedReservation(), failure)
    }

    override fun recover(replacement: ExecutionReservation) = guarded {
        val interrupted = interruptedReservation()
        validateNewReservation(replacement)
        insert(replacement)
        check(jdbc.sql("UPDATE extraction_jobs SET current_attempt_id = :attempt WHERE id = :job AND current_attempt_id = :interrupted")
            .param("attempt", replacement.attempt.id).param("job", storedJob.id).param("interrupted", interrupted.attempt.id).update() == 1) {
            "A tentativa interrompida deixou de ser a reserva atual."
        }
        currentId = replacement.attempt.id
    }

    private fun insertFailure(reservation: ExecutionReservation, failure: ExecutionFailure) {
        val report = failure.report
        require(report.jobId == storedJob.id && report.attemptId == reservation.attempt.id) { "A falha não pertence à extração e tentativa atuais." }
        require(failure.recordedAt == storedObservedAt) { "A falha deve usar o relógio da transação." }
        PostgresText.validate(report.jobId, report.attemptId, report.code, report.message)
        jdbc.sql("""
            INSERT INTO execution_outcomes (attempt_id, job_id, kind, recorded_at, failure_code, failure_message)
            VALUES (:attempt, :job, 'failed', :recorded, :code, :message)
        """.trimIndent()).params(mapOf("attempt" to report.attemptId, "job" to report.jobId,
            "recorded" to failure.recordedAt.atOffset(ZoneOffset.UTC), "code" to report.code, "message" to report.message)).update()
    }

    private fun interruptedReservation(): ExecutionReservation {
        val reservation = checkNotNull(currentReservation) { "A extração não possui reserva atual." }
        check(!reservation.isActiveAt(storedObservedAt)) { "A reserva atual ainda está vigente." }
        check(completion == null && failure(reservation.attempt.id) == null) { "A execução já possui estado terminal." }
        return reservation
    }

    private fun mutableReservation(): ExecutionReservation {
        val reservation = checkNotNull(currentReservation) { "A extração não possui reserva atual." }
        check(reservation.isActiveAt(storedObservedAt)) { "A reserva de execução expirou." }
        check(completion == null && failure(reservation.attempt.id) == null) { "A execução já possui estado terminal." }
        return reservation
    }

    override fun reserve(reservation: ExecutionReservation) = guarded {
        check(completion == null) { "A extração já possui resultado aceito." }
        check(currentId == null) { "A extração já possui uma reserva de execução." }
        validateNewReservation(reservation)
        insert(reservation)
        check(jdbc.sql("UPDATE extraction_jobs SET current_attempt_id = :attempt WHERE id = :job AND current_attempt_id IS NULL")
            .param("attempt", reservation.attempt.id).param("job", storedJob.id).update() == 1) {
            "A extração não está disponível para uma nova reserva."
        }
        currentId = reservation.attempt.id
    }

    override fun close() {
        active = false
    }

    private fun find(column: String, value: String): ExecutionReservation? =
        jdbc.sql("SELECT *, id AS reservation_id FROM execution_reservations WHERE job_id = :job AND $column = :value")
            .param("job", storedJob.id).param("value", value).query { row, _ -> ExecutionRowMapping.reservation(row) }.optional().orElse(null)

    private fun insert(reservation: ExecutionReservation) {
        jdbc.sql("""
            INSERT INTO execution_reservations
            (id, job_id, acquisition_key, executor_id, source_bucket, source_key, source_version_id,
             destination_bucket, destination_key, destination_version_id, created_at, lease_expires_at)
            VALUES (:id, :job, :key, :executor, :sourceBucket, :sourceKey, :sourceVersion,
                    :destinationBucket, :destinationKey, :destinationVersion, :created, :expires)
        """.trimIndent()).params(mapOf(
            "id" to reservation.attempt.id, "job" to storedJob.id,
            "key" to reservation.acquisitionKey, "executor" to reservation.executorId,
            "sourceBucket" to reservation.source.bucket, "sourceKey" to reservation.source.key,
            "sourceVersion" to reservation.source.versionId,
            "destinationBucket" to reservation.destination.bucket, "destinationKey" to reservation.destination.key,
            "destinationVersion" to reservation.destination.versionId,
            "created" to reservation.attempt.createdAt.atOffset(ZoneOffset.UTC),
            "expires" to reservation.leaseExpiresAt.atOffset(ZoneOffset.UTC),
        )).update()
    }

    private fun validateNewReservation(reservation: ExecutionReservation) {
        require(reservation.attempt.jobId == storedJob.id) { "A reserva pertence a outra extração." }
        require(reservation.attempt.createdAt == storedObservedAt) { "A criação da reserva deve usar o relógio da transação." }
        require(reservation.source == storedSource) { "A origem da reserva diverge do vídeo registrado." }
        validateText(reservation)
    }

    private fun validateText(reservation: ExecutionReservation) {
        PostgresText.validate(reservation.attempt.id, reservation.attempt.jobId, reservation.acquisitionKey, reservation.executorId,
            reservation.source.bucket, reservation.source.key, reservation.source.versionId,
            reservation.destination.bucket, reservation.destination.key, reservation.destination.versionId)
    }

    private fun <T> guarded(action: () -> T): T {
        check(active && Thread.currentThread() === owner && TransactionSynchronizationManager.isActualTransactionActive() &&
            TransactionSynchronizationManager.isSynchronizationActive() &&
            TransactionSynchronizationManager.getSynchronizations().any { it === transaction }) { "A sessão de coordenação só pode ser usada na transação e thread de origem." }
        return action()
    }
}
