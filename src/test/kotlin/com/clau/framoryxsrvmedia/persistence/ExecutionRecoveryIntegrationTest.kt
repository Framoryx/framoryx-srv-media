package com.clau.framoryxsrvmedia.persistence

import com.clau.framoryxsrvmedia.adapter.observability.IntegrationExecutor
import com.clau.framoryxsrvmedia.adapter.out.persistence.DatabaseExecutor
import com.clau.framoryxsrvmedia.adapter.out.persistence.PostgresExecutionCoordinationStore
import com.clau.framoryxsrvmedia.application.coordination.AcquisitionOutcome
import com.clau.framoryxsrvmedia.application.coordination.AcquisitionRequest
import com.clau.framoryxsrvmedia.application.coordination.AttemptRequest
import com.clau.framoryxsrvmedia.application.coordination.CompletionRequest
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOutcome
import com.clau.framoryxsrvmedia.application.coordination.CoordinationRejection
import com.clau.framoryxsrvmedia.application.coordination.FailureRequest
import com.clau.framoryxsrvmedia.application.coordination.LookupOutcome
import com.clau.framoryxsrvmedia.application.coordination.RecoveryPolicy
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
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation
import com.clau.framoryxsrvmedia.domain.entity.ExtractionAttempt
import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob
import com.clau.framoryxsrvmedia.domain.entity.Video
import com.clau.framoryxsrvmedia.domain.enums.ExtractionMode
import com.clau.framoryxsrvmedia.domain.enums.ImageFormat
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionOptions
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionResult
import com.clau.framoryxsrvmedia.domain.valueobject.FailureReport
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import com.clau.framoryxsrvmedia.domain.valueobject.VideoSegment
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.postgresql.PostgreSQLContainer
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
import kotlin.test.assertNotEquals

@Tag("postgres-integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(properties = ["spring.autoconfigure.exclude=", "management.health.rabbit.enabled=false"])
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ExecutionRecoveryIntegrationTest {
    companion object {
        private val postgres = PostgreSQLContainer("postgres:18-alpine").withDatabaseName("framoryx_recovery_test")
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
    fun `new delivery after expiry creates a new attempt and keeps the full reservation history`() {
        val job = register()
        val acquire = acquire(RecoveryPolicy.Enabled(3))
        val interrupted = assigned(acquire.acquire(request(job, "delivery-1")))
        expire()

        val recovered = assigned(acquire.acquire(request(job, "delivery-2")))

        assertNotEquals(interrupted.attempt.id, recovered.attempt.id)
        assertNotEquals(interrupted.destination, recovered.destination)
        assertEquals(recovered.attempt.id, currentAttempt(job))
        assertEquals(2L, reservationCount())
        assertEquals(listOf("delivery-1", "delivery-2"), acquisitionKeys(job))
        assertEquals(recovered.attempt.id, assertIs<LookupOutcome.Active>(lookup().lookup(job.id)).attemptId)
        assertEquals(0L, outcomeCount())
    }

    @Test
    fun `interrupted worker cannot replay renew complete or fail after recovery`() {
        val job = register()
        val acquire = acquire(RecoveryPolicy.Enabled(3))
        val first = request(job, "delivery-1")
        val interrupted = assigned(acquire.acquire(first))
        expire()
        assigned(acquire.acquire(request(job, "delivery-2")))
        val old = AttemptRequest(job.id, interrupted.attempt.id, "executor")

        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE), acquire.acquire(first))
        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ACQUISITION_OWNER_MISMATCH), acquire.acquire(first.copy(executorId = "other")))
        assertEquals(rejected(CoordinationRejection.ATTEMPT_OBSOLETE), RenewExtraction(store(), observer, lease).renew(old))
        assertEquals(rejected(CoordinationRejection.ATTEMPT_OBSOLETE), CompleteExtraction(store(), observer).complete(CompletionRequest(result(job, interrupted), "executor")))
        assertEquals(rejected(CoordinationRejection.ATTEMPT_OBSOLETE), FailExtraction(store(), observer).fail(FailureRequest(report(interrupted), "executor")))
        assertEquals(2L, reservationCount())
        assertEquals(0L, outcomeCount())
    }

    @Test
    fun `active reservation is not replaced before expiry`() {
        val job = register()
        val acquire = acquire(RecoveryPolicy.Enabled(3))
        val current = assigned(acquire.acquire(request(job, "delivery-1")))

        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_UNAVAILABLE), acquire.acquire(request(job, "delivery-2")))
        assertEquals(current.attempt.id, currentAttempt(job))
        assertEquals(1L, reservationCount())
    }

    @Test
    fun `concurrent deliveries after expiry create exactly one replacement`() {
        val job = register()
        val acquire = acquire(RecoveryPolicy.Enabled(5))
        assigned(acquire.acquire(request(job, "delivery-0")))
        expire()
        val barrier = CyclicBarrier(3)
        val outcomes = Executors.newFixedThreadPool(3).use { pool ->
            (1..3).map { i -> pool.submit(Callable { barrier.await(5, TimeUnit.SECONDS); acquire.acquire(request(job, "delivery-$i", "executor-$i")) }) }
                .map { it.get(15, TimeUnit.SECONDS) }
        }

        assertEquals(1, outcomes.count { it is AcquisitionOutcome.Assigned })
        assertEquals(List(2) { AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_UNAVAILABLE) }, outcomes.filterIsInstance<AcquisitionOutcome.Rejected>())
        assertEquals(2L, reservationCount())
        assertEquals(2L, jdbc().sql("SELECT count(DISTINCT (destination_bucket, destination_key)) FROM execution_reservations").query(Long::class.java).single())
    }

    @Test
    fun `reaching the maximum records attempts exhausted once and replays it`() {
        val job = register()
        val acquire = acquire(RecoveryPolicy.Enabled(2))
        assigned(acquire.acquire(request(job, "delivery-1")))
        expire()
        val last = assigned(acquire.acquire(request(job, "delivery-2")))
        expire()

        val exhausted = assertIs<AcquisitionOutcome.Failed>(acquire.acquire(request(job, "delivery-3"))).failure
        val replay = assertIs<AcquisitionOutcome.Failed>(acquire.acquire(request(job, "delivery-4"))).failure

        assertEquals(exhausted, replay)
        assertEquals(last.attempt.id, exhausted.report.attemptId)
        assertEquals("attempts_exhausted", exhausted.report.code)
        assertEquals(exhausted, assertIs<LookupOutcome.Failed>(lookup().lookup(job.id)).failure)
        assertEquals(1L, outcomeCount())
        assertEquals("failed", jdbc().sql("SELECT kind FROM execution_outcomes").query(String::class.java).single())
        assertEquals(2L, reservationCount())
        assertEquals(rejected(CoordinationRejection.FAILURE_CONFLICT), FailExtraction(store(), observer).fail(FailureRequest(report(last), "executor")))
    }

    @Test
    fun `explicitly reported failure is never recovered`() {
        val job = register()
        val acquire = acquire(RecoveryPolicy.Enabled(3))
        val current = assigned(acquire.acquire(request(job, "delivery-1")))
        val failed = assertIs<TransitionOutcome.Failed>(FailExtraction(store(), observer).fail(FailureRequest(report(current), "executor"))).failure
        expire()

        assertEquals(AcquisitionOutcome.Failed(failed), acquire.acquire(request(job, "delivery-2")))
        assertEquals(1L, reservationCount())
        assertEquals(1L, outcomeCount())
    }

    @Test
    fun `accepted completion takes precedence over recovery and exhaustion`() {
        val job = register()
        val acquire = acquire(RecoveryPolicy.Enabled(1))
        val current = assigned(acquire.acquire(request(job, "delivery-1")))
        val completed = assertIs<TransitionOutcome.Completed>(CompleteExtraction(store(), observer).complete(CompletionRequest(result(job, current), "executor"))).completion
        expire()

        assertEquals(AcquisitionOutcome.Completed(completed), acquire.acquire(request(job, "delivery-2")))
        assertEquals(1L, reservationCount())
        assertEquals(1L, outcomeCount())
    }

    @Test
    fun `failed recovery transaction rolls back the replacement and keeps the interrupted pointer`() {
        val job = register()
        val interrupted = assigned(acquire(RecoveryPolicy.Enabled(3)).acquire(request(job, "delivery-1")))
        expire()
        val failure = IllegalStateException("Falha controlada após recuperar.")

        assertEquals(failure, assertFailsWith<IllegalStateException> {
            store().withJob(job.id) { session ->
                val attempt = ExtractionAttempt("attempt-rollback", job.id, session.observedAt)
                session.recover(ExecutionReservation(attempt, "delivery-2", "executor", session.source,
                    ObjectReference("archives", "rollback.zip"), session.observedAt.plus(lease)))
                throw failure
            }
        })
        assertEquals(interrupted.attempt.id, currentAttempt(job))
        assertEquals(1L, reservationCount())
    }

    @Test
    fun `port refuses recovery or exhaustion while the current reservation is active`() {
        val job = register()
        val current = assigned(acquire(RecoveryPolicy.Enabled(3)).acquire(request(job, "delivery-1")))
        assertFailsWith<IllegalStateException> {
            store().withJob(job.id) { session ->
                session.recover(ExecutionReservation(ExtractionAttempt("early", job.id, session.observedAt), "delivery-2", "executor",
                    session.source, ObjectReference("archives", "early.zip"), session.observedAt.plus(lease)))
            }
        }
        assertFailsWith<IllegalStateException> {
            store().withJob(job.id) { session ->
                session.exhaust(ExecutionFailure(report(current), session.observedAt))
            }
        }
        assertEquals(1L, reservationCount())
        assertEquals(0L, outcomeCount())
    }

    @Test
    fun `disabled recovery keeps the interrupted job ineligible`() {
        val job = register()
        val acquire = acquire(RecoveryPolicy.Disabled)
        assigned(acquire.acquire(request(job, "delivery-1")))
        expire()

        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.JOB_NOT_ELIGIBLE), acquire.acquire(request(job, "delivery-2")))
        assertEquals(1L, reservationCount())
    }

    private fun acquire(policy: RecoveryPolicy) = AcquireExtraction(store(),
        ArchiveDestinationFactory { ObjectReference("archives", "${it.id}.zip") }, AttemptIdGenerator { UUID.randomUUID().toString() },
        observer, lease, policy)
    private fun lookup() = LookupExtraction(store(), observer)
    private fun assigned(outcome: AcquisitionOutcome) = assertIs<AcquisitionOutcome.Assigned>(outcome).reservation
    private fun request(job: ExtractionJob, key: String, executor: String = "executor") = AcquisitionRequest(job.id, key, executor)
    private fun result(job: ExtractionJob, reservation: ExecutionReservation) = ExtractionResult(job.id, job.videoId, reservation.attempt.id,
        reservation.destination, 3, 120000, Duration.ofSeconds(2))
    private fun report(reservation: ExecutionReservation) = FailureReport(reservation.attempt.jobId, reservation.attempt.id, "processing_failed", "Não foi possível processar o vídeo.")
    private fun rejected(reason: CoordinationRejection) = TransitionOutcome.Rejected(reason)
    private fun jdbc() = JdbcClient.create(dataSource)
    private fun store() = PostgresExecutionCoordinationStore(jdbc(), DatabaseExecutor(integrations, JdbcTransactionManager(dataSource)))
    private fun reservationCount() = jdbc().sql("SELECT count(*) FROM execution_reservations").query(Long::class.java).single()
    private fun outcomeCount() = jdbc().sql("SELECT count(*) FROM execution_outcomes").query(Long::class.java).single()
    private fun currentAttempt(job: ExtractionJob) = jdbc().sql("SELECT current_attempt_id FROM extraction_jobs WHERE id = :job")
        .param("job", job.id).query(String::class.java).single()
    private fun acquisitionKeys(job: ExtractionJob) = jdbc().sql("SELECT acquisition_key FROM execution_reservations WHERE job_id = :job ORDER BY created_at, acquisition_key")
        .param("job", job.id).query(String::class.java).list()
    private fun expire() {
        jdbc().sql("UPDATE execution_reservations SET created_at = clock_timestamp() - INTERVAL '2 seconds', lease_expires_at = clock_timestamp() - INTERVAL '1 second' WHERE lease_expires_at > clock_timestamp() - INTERVAL '1 second'").update()
    }

    private fun register(): ExtractionJob {
        val video = Video("video-${UUID.randomUUID()}", "owner", ObjectReference("sources", "videos/${UUID.randomUUID()}.mp4"), Instant.parse("2026-11-29T12:00:00Z"))
        videos.create(video)
        val options = ExtractionOptions(ExtractionMode.SAMPLING, listOf(VideoSegment(Duration.ZERO, Duration.ofSeconds(2))), ImageFormat.PNG, Duration.ofSeconds(1))
        val job = ExtractionJob("job-${UUID.randomUUID()}", video.id, "requester", options, video.uploadedAt)
        registrations.register(job, ExtractionDispatch(UUID.randomUUID().toString(), job.id), DispatchContext("correlation", "journal", "session"))
        return job
    }
}
