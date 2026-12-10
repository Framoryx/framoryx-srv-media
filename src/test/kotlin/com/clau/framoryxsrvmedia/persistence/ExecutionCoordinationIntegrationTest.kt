package com.clau.framoryxsrvmedia.persistence

import com.clau.framoryxsrvmedia.adapter.observability.IntegrationExecutor
import com.clau.framoryxsrvmedia.adapter.out.persistence.DatabaseExecutor
import com.clau.framoryxsrvmedia.adapter.out.persistence.PostgresExecutionCoordinationStore
import com.clau.framoryxsrvmedia.application.coordination.AcquisitionOutcome
import com.clau.framoryxsrvmedia.application.coordination.CoordinationRejection
import com.clau.framoryxsrvmedia.application.coordination.AcquisitionRequest
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOutcome
import com.clau.framoryxsrvmedia.application.coordination.LookupOutcome
import com.clau.framoryxsrvmedia.application.exception.PersistenceConflictException
import com.clau.framoryxsrvmedia.application.message.DispatchContext
import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch
import com.clau.framoryxsrvmedia.application.port.out.ArchiveDestinationFactory
import com.clau.framoryxsrvmedia.application.port.out.AttemptIdGenerator
import com.clau.framoryxsrvmedia.application.port.out.CoordinationObserver
import com.clau.framoryxsrvmedia.application.port.out.ExtractionRegistrationStore
import com.clau.framoryxsrvmedia.application.port.out.LockedExtraction
import com.clau.framoryxsrvmedia.application.port.out.VideoStore
import com.clau.framoryxsrvmedia.application.usecase.AcquireExtraction
import com.clau.framoryxsrvmedia.application.usecase.LookupExtraction
import com.clau.framoryxsrvmedia.domain.entity.ExtractionAttempt
import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob
import com.clau.framoryxsrvmedia.domain.entity.Video
import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation
import com.clau.framoryxsrvmedia.domain.enums.ExtractionMode
import com.clau.framoryxsrvmedia.domain.enums.ImageFormat
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionOptions
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import com.clau.framoryxsrvmedia.domain.valueobject.VideoSegment
import com.zaxxer.hikari.HikariDataSource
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
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Tag("postgres-integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(properties = ["spring.autoconfigure.exclude=", "management.health.rabbit.enabled=false"])
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ExecutionCoordinationIntegrationTest {
    companion object {
        private val postgres = PostgreSQLContainer("postgres:18-alpine").withDatabaseName("framoryx_coordination_test")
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

    private val lease = Duration.ofSeconds(30)
    private val observer = object : CoordinationObserver {
        override fun <T : CoordinationOutcome> observe(operation: CoordinationOperation, jobId: String, action: () -> T): T = action()
    }

    @BeforeEach
    fun clearRows() { jdbc().sql("TRUNCATE media_videos CASCADE").update() }

    @AfterAll
    fun stopDatabase() = postgres.stop()

    @Test
    fun `missing and unassigned lookups have no effects`() {
        val store = store()
        val acquire = acquire(store)
        val lookup = LookupExtraction(store, observer)
        assertEquals(LookupOutcome.NotFound, lookup.lookup("missing"))
        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.JOB_NOT_FOUND), acquire.acquire(AcquisitionRequest("missing", "key", "executor")))
        val job = register()
        repeat(2) { assertEquals(LookupOutcome.Unassigned, lookup.lookup(job.id)) }
        assertEquals(0L, reservationCount())
        assertTrue(jdbc().sql("SELECT current_attempt_id IS NULL FROM extraction_jobs WHERE id = :job").param("job", job.id)
            .query(Boolean::class.java).single())
    }

    @Test
    fun `acquisition preserves opaque data exact job nanos and persisted reservation snapshot`() {
        val job = register()
        val store = store()
        val request = AcquisitionRequest(job.id, " chave 😀 ", " executor 😀 ")
        val assigned = assertIs<AcquisitionOutcome.Assigned>(acquire(store).acquire(request))
        assertEquals(job, assigned.job)
        assertEquals(" bucket 😀 ", assigned.reservation.source.bucket)
        assertEquals("source/" + "á".repeat(4000), assigned.reservation.source.key)
        assertEquals(" version 😀 ", assigned.reservation.source.versionId)
        assertEquals(request.acquisitionKey, assigned.reservation.acquisitionKey)
        assertEquals(request.executorId, assigned.reservation.executorId)
        assertEquals(lease, Duration.between(assigned.reservation.attempt.createdAt, assigned.reservation.leaseExpiresAt))
        assertEquals(assigned.reservation, assertNotNull(store.snapshot(job.id)).reservation)
        assertEquals(LookupOutcome.Active(assigned.reservation.attempt.id, assigned.reservation.leaseExpiresAt), LookupExtraction(store, observer).lookup(job.id))
        independent { connection ->
            connection.prepareStatement("SELECT current_attempt_id FROM extraction_jobs WHERE id = ?").use { statement ->
                statement.setString(1, job.id)
                statement.executeQuery().use { row -> assertTrue(row.next()); assertEquals(assigned.reservation.attempt.id, row.getString(1)) }
            }
        }
    }

    @Test
    fun `different concurrent acquisitions serialize on one job and reject the loser`() {
        val job = register()
        val barrier = CyclicBarrier(2)
        val acquire = acquire(store())
        val outcomes = Executors.newFixedThreadPool(2).use { pool ->
            (1..2).map { i -> pool.submit(Callable { barrier.await(5, TimeUnit.SECONDS); acquire.acquire(AcquisitionRequest(job.id, "key-$i", "executor-$i")) }) }
                .map { it.get(15, TimeUnit.SECONDS) }
        }
        assertEquals(1, outcomes.count { it is AcquisitionOutcome.Assigned })
        assertEquals(listOf(AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_UNAVAILABLE)), outcomes.filterIsInstance<AcquisitionOutcome.Rejected>())
        assertEquals(1L, reservationCount())
    }

    @Test
    fun `same concurrent acquisition converges without extending lease or allocating a second destination`() {
        val job = register()
        val ids = AtomicInteger()
        val destinationCalls = AtomicInteger()
        val acquire = AcquireExtraction(store(), ArchiveDestinationFactory { attempt -> destinationCalls.incrementAndGet(); ObjectReference("archives", "${attempt.id}.zip") },
            AttemptIdGenerator { "attempt-${ids.incrementAndGet()}" }, observer, lease)
        val request = AcquisitionRequest(job.id, "same-key", "same-executor")
        val barrier = CyclicBarrier(2)
        val outcomes = Executors.newFixedThreadPool(2).use { pool ->
            (1..2).map { pool.submit(Callable { barrier.await(5, TimeUnit.SECONDS); acquire.acquire(request) }) }.map { it.get(15, TimeUnit.SECONDS) }
        }
        assertIs<AcquisitionOutcome.Assigned>(outcomes[0])
        assertEquals(outcomes[0], outcomes[1])
        assertEquals(outcomes[0], acquire.acquire(request))
        assertEquals(1, ids.get())
        assertEquals(1, destinationCalls.get())
        assertEquals(1L, reservationCount())
    }

    @Test
    fun `replay binds acquisition to executor and reads the current persisted lease`() {
        val job = register()
        val store = store()
        val acquire = acquire(store)
        val request = AcquisitionRequest(job.id, "same-key", "executor")
        val initial = assertIs<AcquisitionOutcome.Assigned>(acquire.acquire(request))
        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ACQUISITION_OWNER_MISMATCH), acquire.acquire(request.copy(executorId = "another")))
        jdbc().sql("UPDATE execution_reservations SET lease_expires_at = lease_expires_at + INTERVAL '1 minute'").update()
        jdbc().sql("UPDATE media_videos SET source_version_id = 'changed-after-assignment' WHERE id = :video").param("video", job.videoId).update()
        val expected = assertNotNull(store.snapshot(job.id)).reservation!!
        val replay = assertIs<AcquisitionOutcome.Assigned>(acquire.acquire(request))
        assertEquals(expected, replay.reservation)
        assertEquals(initial.reservation.attempt, replay.reservation.attempt)
        assertEquals(initial.reservation.source, replay.reservation.source)
        assertEquals(initial.reservation.leaseExpiresAt.plusSeconds(60), replay.reservation.leaseExpiresAt)
    }

    @Test
    fun `expired lease is never presented as active renewed or implicitly replaced`() {
        val job = register()
        val store = store()
        val acquire = acquire(store)
        val request = AcquisitionRequest(job.id, "key", "executor")
        acquire.acquire(request)
        jdbc().sql("UPDATE execution_reservations SET created_at = clock_timestamp() - INTERVAL '2 seconds', lease_expires_at = clock_timestamp() - INTERVAL '1 second'").update()
        val before = assertNotNull(store.snapshot(job.id)).reservation
        assertEquals(LookupOutcome.Unassigned, LookupExtraction(store, observer).lookup(job.id))
        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE), acquire.acquire(request))
        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.JOB_NOT_ELIGIBLE), acquire.acquire(request.copy(acquisitionKey = "new-key")))
        assertEquals(before, assertNotNull(store.snapshot(job.id)).reservation)
        assertEquals(1L, reservationCount())
    }

    @Test
    fun `superseded acquisition is rejected even if its own lease has not expired`() {
        val job = register()
        val store = store()
        val request = AcquisitionRequest(job.id, "old-key", "executor")
        val acquire = acquire(store)
        val initial = assertIs<AcquisitionOutcome.Assigned>(acquire.acquire(request))
        val replacementId = UUID.randomUUID().toString()
        jdbc().sql("""
            INSERT INTO execution_reservations
            SELECT :id, job_id, 'replacement', executor_id, source_bucket, source_key, source_version_id,
                destination_bucket, :destination, destination_version_id, created_at, lease_expires_at
            FROM execution_reservations WHERE id = :previous
        """.trimIndent()).param("id", replacementId).param("destination", "$replacementId.zip").param("previous", initial.reservation.attempt.id).update()
        jdbc().sql("UPDATE extraction_jobs SET current_attempt_id = :id WHERE id = :job").param("id", replacementId).param("job", job.id).update()
        assertEquals(AcquisitionOutcome.Rejected(CoordinationRejection.ATTEMPT_OBSOLETE), acquire.acquire(request))
        assertEquals(replacementId, assertIs<LookupOutcome.Active>(LookupExtraction(store, observer).lookup(job.id)).attemptId)
    }

    @Test
    fun `allocation failure and post-insert failure roll back the whole reservation`() {
        val job = register()
        val store = store()
        val failure = IllegalStateException("Falha controlada após gravar reserva.")
        assertEquals(failure, assertFailsWith<IllegalStateException> {
            store.withJob(job.id) { session ->
                val attempt = com.clau.framoryxsrvmedia.domain.entity.ExtractionAttempt("attempt-rollback", job.id, session.observedAt)
                session.reserve(ExecutionReservation(attempt, "key", "executor", session.source, ObjectReference("archives", "rollback.zip"), session.observedAt.plus(lease)))
                throw failure
            }
        })
        assertEquals(0L, reservationCount())
        assertEquals(LookupOutcome.Unassigned, LookupExtraction(store, observer).lookup(job.id))
        val invalid = AcquireExtraction(store, ArchiveDestinationFactory { throw failure }, AttemptIdGenerator { "unused" }, observer, lease)
        assertEquals(failure, assertFailsWith<IllegalStateException> { invalid.acquire(AcquisitionRequest(job.id, "key", "executor")) })
        assertEquals(0L, reservationCount())
    }

    @Test
    fun `session cannot escape its transaction or cross threads and nested transactions are rejected`() {
        val job = register()
        val store = store()
        lateinit var escaped: LockedExtraction
        store.withJob(job.id) { session ->
            escaped = session
            Executors.newSingleThreadExecutor().use { pool ->
                assertTrue(pool.submit(Callable { runCatching { session.job }.exceptionOrNull() is IllegalStateException }).get(5, TimeUnit.SECONDS))
            }
            assertFailsWith<IllegalStateException> { store.withJob(job.id) { it.job } }
            assertFailsWith<IllegalStateException> { store.snapshot(job.id) }
            val reservation = ExecutionReservation(ExtractionAttempt("nested-attempt", job.id, session.observedAt),
                "nested-key", "executor", session.source, ObjectReference("archives", "nested.zip"), session.observedAt.plus(lease))
            TransactionTemplate(JdbcTransactionManager(dataSource)).apply {
                propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
            }.executeWithoutResult {
                assertFailsWith<IllegalStateException> { session.job }
                assertFailsWith<IllegalStateException> { session.acquisition("nested-key") }
                assertFailsWith<IllegalStateException> { session.reserve(reservation) }
                assertEquals(0L, reservationCount())
            }
            assertEquals(job, session.job)
            session.reserve(reservation)
            assertEquals(reservation, session.currentReservation)
            session.job
        }
        assertEquals(1L, reservationCount())
        assertFailsWith<IllegalStateException> { escaped.job }
        assertFailsWith<IllegalStateException> { escaped.source }
        assertFailsWith<IllegalStateException> { escaped.observedAt }
        assertFailsWith<IllegalStateException> { escaped.currentReservation }
        assertFailsWith<IllegalStateException> { escaped.acquisition("key") }
    }

    @Test
    fun `ambient transaction rejects coordination without assigning any attempt`() {
        val job = register()
        val store = store()
        TransactionTemplate(JdbcTransactionManager(dataSource)).executeWithoutResult {
            assertFailsWith<IllegalStateException> { acquire(store).acquire(AcquisitionRequest(job.id, "key", "executor")) }
            assertFailsWith<IllegalStateException> { store.snapshot(job.id) }
        }
        assertEquals(0L, reservationCount())
    }

    @Test
    fun `explicit commit remains visible when datasource defaults to autoCommit false`() {
        val job = register()
        HikariDataSource().apply {
            jdbcUrl = postgres.jdbcUrl; username = postgres.username; password = postgres.password
            isAutoCommit = false; maximumPoolSize = 1; minimumIdle = 0
        }.use { pool ->
            val store = store(pool)
            val assigned = assertIs<AcquisitionOutcome.Assigned>(acquire(store).acquire(AcquisitionRequest(job.id, "key", "executor")))
            assertEquals(assigned.reservation, assertNotNull(store().snapshot(job.id)).reservation)
            assertEquals(assigned.reservation, assertNotNull(store.snapshot(job.id)).reservation)
        }
    }

    @Test
    fun `database time is captured after waiting for the job lock and lookup never waits for it`() {
        val job = register()
        val store = store()
        independent { connection ->
            connection.autoCommit = false
            connection.prepareStatement("SELECT id FROM extraction_jobs WHERE id = ? FOR UPDATE").use { statement -> statement.setString(1, job.id); statement.executeQuery().close() }
            Executors.newFixedThreadPool(2).use { pool ->
                try {
                    val started = CountDownLatch(1)
                    val waiting = pool.submit(Callable { started.countDown(); acquire(store).acquire(AcquisitionRequest(job.id, "key", "executor")) })
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    awaitLockWait()
                    assertEquals(LookupOutcome.Unassigned, pool.submit(Callable { LookupExtraction(store, observer).lookup(job.id) }).get(5, TimeUnit.SECONDS))
                    val released = connection.createStatement().use { statement ->
                        statement.executeQuery("SELECT clock_timestamp()").use { row -> row.next(); row.getTimestamp(1).toInstant() }
                    }
                    connection.commit()
                    val assigned = assertIs<AcquisitionOutcome.Assigned>(waiting.get(15, TimeUnit.SECONDS))
                    assertTrue(assigned.reservation.attempt.createdAt >= released)
                } finally {
                    connection.rollback()
                }
            }
        }
    }

    @Test
    fun `constraints preserve job ownership history and exclusive destinations`() {
        val firstJob = register()
        val secondJob = register()
        val store = store()
        val shared = ObjectReference("archives", "exclusive.zip")
        val factory = ArchiveDestinationFactory { shared }
        val acquire = AcquireExtraction(store, factory, AttemptIdGenerator { UUID.randomUUID().toString() }, observer, lease)
        val assigned = assertIs<AcquisitionOutcome.Assigned>(acquire.acquire(AcquisitionRequest(firstJob.id, "key", "executor")))
        assertFailsWith<PersistenceConflictException> { acquire.acquire(AcquisitionRequest(secondJob.id, "other", "executor")) }
        assertEquals(1L, reservationCount())
        assertFailsWith<DataIntegrityViolationException> {
            jdbc().sql("UPDATE extraction_jobs SET current_attempt_id = :attempt WHERE id = :job")
                .param("attempt", assigned.reservation.attempt.id).param("job", secondJob.id).update()
        }
        assertFailsWith<DataIntegrityViolationException> {
            jdbc().sql("""
                INSERT INTO execution_reservations
                SELECT 'duplicate-key', job_id, acquisition_key, executor_id, source_bucket, source_key, source_version_id,
                    destination_bucket, 'another-destination.zip', destination_version_id, created_at, lease_expires_at
                FROM execution_reservations
            """.trimIndent()).update()
        }
    }

    @Test
    fun `migration from previous schema keeps jobs unassigned and creates no synthetic attempts`() {
        val schema = "coordination_${UUID.randomUUID().toString().replace("-", "")}"
        val config = Flyway.configure().dataSource(postgres.jdbcUrl, postgres.username, postgres.password).schemas(schema).defaultSchema(schema)
        assertEquals(2, config.target("2").load().migrate().migrationsExecuted)
        independent { connection ->
            connection.createStatement().use { statement ->
                statement.execute("INSERT INTO $schema.media_videos VALUES ('video', 'owner', 'bucket', 'key', NULL, 0, 0, 1, 0)")
                statement.execute("INSERT INTO $schema.extraction_jobs VALUES ('job', 'video', 'owner', 0, 0, 'all_frames', 'png', 0, 0)")
            }
        }
        assertEquals(2, config.target("latest").load().migrate().migrationsExecuted)
        independent { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT current_attempt_id IS NULL FROM $schema.extraction_jobs WHERE id = 'job'").use { row -> assertTrue(row.next()); assertTrue(row.getBoolean(1)) }
                statement.executeQuery("SELECT count(*) FROM $schema.execution_reservations").use { row -> assertTrue(row.next()); assertEquals(0, row.getInt(1)) }
                statement.execute("DROP SCHEMA $schema CASCADE")
            }
        }
    }

    private fun store(source: DataSource = dataSource) = PostgresExecutionCoordinationStore(JdbcClient.create(source), DatabaseExecutor(integrations, JdbcTransactionManager(source)))
    private fun acquire(store: PostgresExecutionCoordinationStore) = AcquireExtraction(store,
        ArchiveDestinationFactory { ObjectReference("archives", "${it.id}.zip", " version 😀 ") }, AttemptIdGenerator { UUID.randomUUID().toString() }, observer, lease)
    private fun jdbc() = JdbcClient.create(dataSource)
    private fun reservationCount() = jdbc().sql("SELECT count(*) FROM execution_reservations").query(Long::class.java).single()
    private fun <T> independent(action: (java.sql.Connection) -> T): T = DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use(action)

    private fun awaitLockWait() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        val observed = independent { connection ->
            while (System.nanoTime() < deadline) {
                val waiting = connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock' AND query LIKE '%FOR UPDATE OF job%'")
                        .use { row -> row.next(); row.getInt(1) > 0 }
                }
                if (waiting) return@independent true
                connection.createStatement().use { it.execute("SELECT pg_sleep(0.02)") }
            }
            false
        }
        check(observed) { "A aquisição não aguardou o bloqueio da extração no prazo esperado." }
    }

    private fun register(): ExtractionJob {
        val video = Video(" vídeo-${UUID.randomUUID()} ", "owner", ObjectReference(" bucket 😀 ", "source/" + "á".repeat(4000), " version 😀 "), Instant.parse("2026-11-29T12:00:00.123456789Z"))
        videos.create(video)
        val options = ExtractionOptions(ExtractionMode.SAMPLING,
            listOf(VideoSegment(Duration.ofNanos(9007199254740993L), Duration.ofNanos(9007199254741003L))), ImageFormat.JPEG, Duration.ofNanos(1))
        val job = ExtractionJob(" job-${UUID.randomUUID()} ", video.id, " requester ", options, video.uploadedAt)
        registrations.register(job, ExtractionDispatch(UUID.randomUUID().toString(), job.id), DispatchContext("correlation", "journal", "session"))
        return job
    }
}
