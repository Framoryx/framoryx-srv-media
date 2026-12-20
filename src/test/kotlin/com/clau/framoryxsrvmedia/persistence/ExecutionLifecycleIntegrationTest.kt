package com.clau.framoryxsrvmedia.persistence

import com.clau.framoryxsrvmedia.adapter.observability.IntegrationExecutor
import com.clau.framoryxsrvmedia.adapter.out.persistence.DatabaseExecutor
import com.clau.framoryxsrvmedia.adapter.out.persistence.PostgresExecutionCoordinationStore
import com.clau.framoryxsrvmedia.application.coordination.AcquisitionOutcome
import com.clau.framoryxsrvmedia.application.coordination.CoordinationRejection
import com.clau.framoryxsrvmedia.application.coordination.AcquisitionRequest
import com.clau.framoryxsrvmedia.application.coordination.AttemptRequest
import com.clau.framoryxsrvmedia.application.coordination.CompletionRequest
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOutcome
import com.clau.framoryxsrvmedia.application.coordination.FailureRequest
import com.clau.framoryxsrvmedia.application.coordination.LookupOutcome
import com.clau.framoryxsrvmedia.application.coordination.TransitionOutcome
import com.clau.framoryxsrvmedia.application.message.DispatchContext
import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch
import com.clau.framoryxsrvmedia.application.port.out.ArchiveDestinationFactory
import com.clau.framoryxsrvmedia.application.port.out.AttemptIdGenerator
import com.clau.framoryxsrvmedia.application.port.out.CoordinationObserver
import com.clau.framoryxsrvmedia.application.port.out.ExtractionRegistrationStore
import com.clau.framoryxsrvmedia.application.port.out.VideoStore
import com.clau.framoryxsrvmedia.application.usecase.AcquireExtraction
import com.clau.framoryxsrvmedia.application.usecase.CompleteExtraction
import com.clau.framoryxsrvmedia.application.usecase.FailExtraction
import com.clau.framoryxsrvmedia.application.usecase.LookupExtraction
import com.clau.framoryxsrvmedia.application.usecase.RenewExtraction
import com.clau.framoryxsrvmedia.domain.entity.ExecutionCompletion
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob
import com.clau.framoryxsrvmedia.domain.entity.Video
import com.clau.framoryxsrvmedia.domain.enums.ExtractionMode
import com.clau.framoryxsrvmedia.domain.enums.ImageFormat
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionOptions
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionResult
import com.clau.framoryxsrvmedia.domain.valueobject.FailureReport
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import com.clau.framoryxsrvmedia.domain.valueobject.VideoSegment
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("postgres-integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(properties = ["spring.autoconfigure.exclude=", "management.health.rabbit.enabled=false"])
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ExecutionLifecycleIntegrationTest {
    companion object {
        private val postgres = PostgreSQLContainer("postgres:18-alpine").withDatabaseName("framoryx_lifecycle_test")
            .withUsername("integration").withPassword(UUID.randomUUID().toString()).withStartupTimeout(Duration.ofMinutes(2))

        @JvmStatic
        @DynamicPropertySource
        fun database(registry: DynamicPropertyRegistry) {
            postgres.start()
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
        }
    }

    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var integrations: IntegrationExecutor
    @Autowired private lateinit var registrations: ExtractionRegistrationStore
    @Autowired private lateinit var videos: VideoStore
    private val lease = Duration.ofMinutes(1)
    private val observer = object : CoordinationObserver {
        override fun <T : CoordinationOutcome> observe(operation: CoordinationOperation, jobId: String, action: () -> T): T = action()
    }

    @BeforeEach
    fun clearRows() { jdbc().sql("TRUNCATE media_videos CASCADE").update() }

    @AfterAll
    fun stopDatabase() = postgres.stop()

    @Test
    fun `renewal extends lease monotonically and expiry cannot be revived`() {
        val assigned = assigned()
        val request = identity(assigned)
        val first = assertIs<TransitionOutcome.Renewed>(RenewExtraction(store(), observer, Duration.ofMinutes(2)).renew(request))
        assertTrue(first.reservation.leaseExpiresAt > assigned.reservation.leaseExpiresAt)
        val second = assertIs<TransitionOutcome.Renewed>(RenewExtraction(store(), observer, Duration.ofSeconds(1)).renew(request))
        assertEquals(first.reservation.leaseExpiresAt, second.reservation.leaseExpiresAt)
        expire()
        val before = store().snapshot(request.jobId)!!.reservation
        assertEquals(rejected(CoordinationRejection.ATTEMPT_OBSOLETE), RenewExtraction(store(), observer, lease).renew(request))
        assertEquals(before, store().snapshot(request.jobId)!!.reservation)
        assertFailsWith<IllegalStateException> { store().withJob(request.jobId) { it.renew(Instant.now().plusSeconds(600)) } }
    }

    @Test
    fun `completion preserves exact metadata and retries converge after expiry including empty version`() {
        val assigned = assigned()
        val request = CompletionRequest(result(assigned), "executor")
        val completed = assertIs<TransitionOutcome.Completed>(complete(request))
        assertEquals(request.result, completed.completion.result)
        assertEquals(completed.completion, store().snapshot(request.result.jobId)!!.completion)
        expire()
        assertEquals(completed, complete(request.copy(result = request.result.copy(archive = request.result.archive.copy(versionId = "")))))
        assertEquals(LookupOutcome.Completed(completed.completion), LookupExtraction(store(), observer).lookup(request.result.jobId))
        assertEquals(AcquisitionOutcome.Completed(completed.completion), acquire(assigned.job))
        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ACQUISITION_OWNER_MISMATCH),
            AcquireExtraction(store(), ArchiveDestinationFactory { error("Destino não deve ser criado.") },
                AttemptIdGenerator { error("Tentativa não deve ser criada.") }, observer, lease)
                .acquire(AcquisitionRequest(assigned.job.id, "key", "other-executor")))
        assertEquals(1L, outcomeCount())
        independent { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT recorded_at, duration_seconds, duration_nanos FROM execution_outcomes").use { row ->
                    assertTrue(row.next())
                    assertEquals(completed.completion.completedAt, row.getTimestamp(1).toInstant())
                    assertEquals(request.result.processingDuration.seconds, row.getLong(2))
                    assertEquals(request.result.processingDuration.nano, row.getInt(3))
                }
            }
        }
    }

    @Test
    fun `invalid assignment metadata and owner mismatch leave execution open`() {
        val assigned = assigned()
        val valid = result(assigned)
        val invalid = listOf(valid.copy(videoId = "other-video"), valid.copy(archive = ObjectReference("wrong", "wrong.zip")))
        invalid.forEach { assertEquals(rejected(CoordinationRejection.INVALID_RESULT), complete(CompletionRequest(it, "executor"))) }
        assertEquals(rejected(CoordinationRejection.ACQUISITION_OWNER_MISMATCH), complete(CompletionRequest(valid, "other")))
        assertEquals(rejected(CoordinationRejection.ACQUISITION_OWNER_MISMATCH), RenewExtraction(store(), observer, lease).renew(identity(assigned).copy(executorId = "other")))
        assertEquals(rejected(CoordinationRejection.ACQUISITION_OWNER_MISMATCH), fail(FailureRequest(report(assigned), "other")))
        assertEquals(0L, outcomeCount())
        assertIs<TransitionOutcome.Completed>(complete(CompletionRequest(valid, "executor")))
        assertEquals(rejected(CoordinationRejection.RESULT_CONFLICT), complete(CompletionRequest(valid.copy(frameCount = valid.frameCount + 1), "executor")))
    }

    @Test
    fun `pinned destination version must match while unpinned accepts storage assigned version`() {
        val pinned = assigned("reserved-version")
        assertEquals(rejected(CoordinationRejection.INVALID_RESULT), complete(CompletionRequest(result(pinned).copy(archive = pinned.reservation.destination.copy(versionId = "different")), "executor")))
        assertIs<TransitionOutcome.Completed>(complete(CompletionRequest(result(pinned), "executor")))
        val unpinned = assigned()
        val versioned = result(unpinned).copy(archive = unpinned.reservation.destination.copy(versionId = "storage-version"))
        assertEquals(versioned, assertIs<TransitionOutcome.Completed>(complete(CompletionRequest(versioned, "executor"))).completion.result)
    }

    @Test
    fun `failure is terminal idempotent and conflicting report cannot overwrite it`() {
        val assigned = assigned()
        val request = FailureRequest(report(assigned), "executor")
        val failed = assertIs<TransitionOutcome.Failed>(fail(request))
        expire()
        assertEquals(failed, fail(request))
        assertEquals(rejected(CoordinationRejection.FAILURE_CONFLICT), fail(request.copy(report = request.report.copy(message = "Outra falha"))))
        assertEquals(failed.failure, store().snapshot(assigned.job.id)!!.failure)
        assertEquals(LookupOutcome.Failed(failed.failure), LookupExtraction(store(), observer).lookup(assigned.job.id))
        assertEquals(rejected(CoordinationRejection.ATTEMPT_OBSOLETE), RenewExtraction(store(), observer, lease).renew(identity(assigned)))
        assertEquals(rejected(CoordinationRejection.ATTEMPT_OBSOLETE), complete(CompletionRequest(result(assigned), "executor")))
        assertEquals(AcquisitionOutcome.Failed(failed.failure), acquire(assigned.job))
        assertEquals(1L, outcomeCount())
    }

    @Test
    fun `concurrent completion and failure accept only one terminal outcome`() {
        val assigned = assigned()
        val outcomes = concurrently(
            { complete(CompletionRequest(result(assigned), "executor")) },
            { fail(FailureRequest(report(assigned), "executor")) },
        )
        assertEquals(1, outcomes.count { it is TransitionOutcome.Completed || it is TransitionOutcome.Failed })
        assertEquals(1, outcomes.count { it is TransitionOutcome.Rejected })
        assertEquals(1L, outcomeCount())
    }

    @Test
    fun `concurrent identical completions converge and conflicting completions do not overwrite`() {
        val assigned = assigned()
        val request = CompletionRequest(result(assigned), "executor")
        val identical = concurrently({ complete(request) }, { complete(request) })
        assertIs<TransitionOutcome.Completed>(identical[0])
        assertEquals(identical[0], identical[1])
        val other = assigned()
        val first = CompletionRequest(result(other), "executor")
        val competing = concurrently({ complete(first) }, { complete(first.copy(result = first.result.copy(archiveSizeBytes = first.result.archiveSizeBytes + 1))) })
        assertEquals(1, competing.count { it is TransitionOutcome.Completed })
        assertEquals(listOf(rejected(CoordinationRejection.RESULT_CONFLICT)), competing.filterIsInstance<TransitionOutcome.Rejected>())
        assertEquals(2L, outcomeCount())
    }

    @Test
    fun `terminal mutation rollback leaves no outcome and successful commit is independently visible`() {
        val assigned = assigned()
        val failure = IllegalStateException("Falha controlada após gravar resultado.")
        assertEquals(failure, assertFailsWith<IllegalStateException> {
            store().withJob(assigned.job.id) { session ->
                session.complete(ExecutionCompletion(result(assigned), session.observedAt))
                throw failure
            }
        })
        assertEquals(0L, outcomeCount())
        assertNull(store().snapshot(assigned.job.id)!!.completion)
        val accepted = assertIs<TransitionOutcome.Completed>(complete(CompletionRequest(result(assigned), "executor")))
        independent { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM execution_outcomes WHERE kind = 'completed'").use { row -> assertTrue(row.next()); assertEquals(1L, row.getLong(1)) }
            }
        }
        assertEquals(accepted.completion, store().snapshot(assigned.job.id)!!.completion)
    }

    @Test
    fun `port rejects reducing lease invalid ownership timestamp and double terminal writes`() {
        val assigned = assigned()
        store().withJob(assigned.job.id) { session ->
            assertFailsWith<IllegalArgumentException> { session.renew(assigned.reservation.leaseExpiresAt.minusSeconds(1)) }
            assertFailsWith<IllegalArgumentException> { session.complete(ExecutionCompletion(result(assigned).copy(videoId = "other"), session.observedAt)) }
            assertFailsWith<IllegalArgumentException> { session.complete(ExecutionCompletion(result(assigned), session.observedAt.minusSeconds(1))) }
            assertFailsWith<IllegalArgumentException> { session.fail(ExecutionFailure(report(assigned).copy(attemptId = "other"), session.observedAt)) }
            assertFailsWith<IllegalArgumentException> { session.fail(ExecutionFailure(report(assigned), session.observedAt.minusSeconds(1))) }
            session.fail(ExecutionFailure(report(assigned), session.observedAt))
            assertFailsWith<IllegalStateException> { session.renew(assigned.reservation.leaseExpiresAt.plusSeconds(1)) }
            assertFailsWith<IllegalStateException> { session.complete(ExecutionCompletion(result(assigned), session.observedAt)) }
            session.job
        }
        assertEquals(1L, outcomeCount())
    }

    @Test
    fun `accepted completion remains visible independently of current attempt pointer`() {
        val assigned = assigned()
        val completed = assertIs<TransitionOutcome.Completed>(complete(CompletionRequest(result(assigned), "executor")))
        jdbc().sql("UPDATE extraction_jobs SET current_attempt_id = NULL WHERE id = :job").param("job", assigned.job.id).update()
        val snapshot = store().snapshot(assigned.job.id)!!
        assertNull(snapshot.reservation)
        assertEquals(completed.completion, snapshot.completion)
        assertEquals(LookupOutcome.Completed(completed.completion), LookupExtraction(store(), observer).lookup(assigned.job.id))
        assertEquals(AcquisitionOutcome.Completed(completed.completion), acquire(assigned.job))
    }

    @Test
    fun `database constraints prevent a second terminal record and a second accepted result per job`() {
        val assigned = assigned()
        complete(CompletionRequest(result(assigned), "executor"))
        assertFailsWith<DataIntegrityViolationException> {
            jdbc().sql("INSERT INTO execution_outcomes SELECT * FROM execution_outcomes").update()
        }
        val replacement = UUID.randomUUID().toString()
        jdbc().sql("""
            INSERT INTO execution_reservations SELECT :id, job_id, 'replacement', executor_id, source_bucket, source_key,
                source_version_id, destination_bucket, :key, destination_version_id, created_at, lease_expires_at FROM execution_reservations
        """.trimIndent()).param("id", replacement).param("key", "$replacement.zip").update()
        assertFailsWith<DataIntegrityViolationException> {
            jdbc().sql("""
                INSERT INTO execution_outcomes SELECT :attempt, job_id, kind, recorded_at, result_video_id, archive_bucket,
                    archive_key, archive_version_id, frame_count, archive_size_bytes, duration_seconds, duration_nanos,
                    failure_code, failure_message FROM execution_outcomes
            """.trimIndent()).param("attempt", replacement).update()
        }
        assertEquals(1L, outcomeCount())
    }

    @Test
    fun `migration from reservation schema preserves attempts without fabricating outcomes`() {
        val schema = "lifecycle_${UUID.randomUUID().toString().replace("-", "")}"
        val config = Flyway.configure().dataSource(postgres.jdbcUrl, postgres.username, postgres.password).schemas(schema).defaultSchema(schema)
        assertEquals(3, config.target("3").load().migrate().migrationsExecuted)
        independent { connection -> connection.createStatement().use { statement ->
            statement.execute("INSERT INTO $schema.media_videos VALUES ('video', 'owner', 'bucket', 'key', NULL, 0, 0, 1, 0)")
            statement.execute("INSERT INTO $schema.extraction_jobs VALUES ('job', 'video', 'owner', 0, 0, 'all_frames', 'png', 0, 0, NULL)")
            statement.execute("INSERT INTO $schema.execution_reservations VALUES ('attempt', 'job', 'key', 'executor', 'bucket', 'key', NULL, 'archives', 'out.zip', NULL, clock_timestamp(), clock_timestamp() + INTERVAL '1 minute')")
            statement.execute("UPDATE $schema.extraction_jobs SET current_attempt_id = 'attempt'")
        } }
        assertEquals(1, config.target("latest").load().migrate().migrationsExecuted)
        independent { connection -> connection.createStatement().use { statement ->
            statement.executeQuery("SELECT current_attempt_id FROM $schema.extraction_jobs").use { row -> assertTrue(row.next()); assertEquals("attempt", row.getString(1)) }
            statement.executeQuery("SELECT count(*) FROM $schema.execution_outcomes").use { row -> assertTrue(row.next()); assertEquals(0L, row.getLong(1)) }
            statement.execute("DROP SCHEMA $schema CASCADE")
        } }
    }

    private fun jdbc() = JdbcClient.create(dataSource)
    private fun store() = PostgresExecutionCoordinationStore(jdbc(), DatabaseExecutor(integrations, JdbcTransactionManager(dataSource)))
    private fun complete(request: CompletionRequest) = CompleteExtraction(store(), observer).complete(request)
    private fun fail(request: FailureRequest) = FailExtraction(store(), observer).fail(request)
    private fun identity(assigned: AcquisitionOutcome.Assigned) = AttemptRequest(assigned.job.id, assigned.reservation.attempt.id, "executor")
    private fun result(assigned: AcquisitionOutcome.Assigned) = ExtractionResult(assigned.job.id, assigned.job.videoId, assigned.reservation.attempt.id,
        assigned.reservation.destination, 9007199254740993L, 9007199254740995L, Duration.ofSeconds(9007199254L, 123456789))
    private fun report(assigned: AcquisitionOutcome.Assigned) = FailureReport(assigned.job.id, assigned.reservation.attempt.id, " falha 😀 ", "Não foi possível processar o vídeo.")
    private fun rejected(reason: CoordinationRejection) = TransitionOutcome.Rejected(reason)
    private fun outcomeCount() = jdbc().sql("SELECT count(*) FROM execution_outcomes").query(Long::class.java).single()
    private fun expire() { jdbc().sql("UPDATE execution_reservations SET created_at = clock_timestamp() - INTERVAL '2 seconds', lease_expires_at = clock_timestamp() - INTERVAL '1 second'").update() }
    private fun <T> independent(action: (java.sql.Connection) -> T): T = DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use(action)
    private fun concurrently(first: () -> TransitionOutcome, second: () -> TransitionOutcome): List<TransitionOutcome> {
        val barrier = CyclicBarrier(2)
        return Executors.newFixedThreadPool(2).use { pool ->
            listOf(first, second).map { action -> pool.submit(Callable { barrier.await(5, TimeUnit.SECONDS); action() }) }.map { it.get(15, TimeUnit.SECONDS) }
        }
    }
    private fun acquire(job: ExtractionJob, version: String? = null) = AcquireExtraction(store(),
        ArchiveDestinationFactory { ObjectReference("archives", "${it.id}.zip", version) }, AttemptIdGenerator { UUID.randomUUID().toString() }, observer, lease)
        .acquire(AcquisitionRequest(job.id, "key", "executor"))
    private fun assigned(version: String? = null): AcquisitionOutcome.Assigned {
        val video = Video(UUID.randomUUID().toString(), "owner", ObjectReference("source", "video.mp4"), Instant.parse("2026-12-09T12:00:00.123456789Z"))
        videos.create(video)
        val job = ExtractionJob(UUID.randomUUID().toString(), video.id, "owner", ExtractionOptions(ExtractionMode.ALL_FRAMES, listOf(VideoSegment(Duration.ZERO, Duration.ofSeconds(1))), ImageFormat.PNG), video.uploadedAt)
        registrations.register(job, ExtractionDispatch(UUID.randomUUID().toString(), job.id), DispatchContext("correlation", "journal", "session"))
        return assertIs(acquire(job, version))
    }
}
