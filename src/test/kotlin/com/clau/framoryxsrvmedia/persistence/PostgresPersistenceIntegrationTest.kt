package com.clau.framoryxsrvmedia.persistence

import com.clau.framoryxsrvmedia.adapter.observability.IntegrationExecutor
import com.clau.framoryxsrvmedia.adapter.out.persistence.DatabaseExecutor
import com.clau.framoryxsrvmedia.adapter.out.persistence.PostgresExtractionRegistrationStore
import com.clau.framoryxsrvmedia.adapter.out.persistence.PostgresVideoStore
import com.clau.framoryxsrvmedia.application.exception.PersistenceException
import com.zaxxer.hikari.HikariDataSource
import com.clau.framoryxsrvmedia.application.exception.PersistenceConflictException
import com.clau.framoryxsrvmedia.application.exception.PersistenceConstraintException
import com.clau.framoryxsrvmedia.application.message.DispatchContext
import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch
import com.clau.framoryxsrvmedia.application.port.out.ExtractionRegistrationStore
import com.clau.framoryxsrvmedia.application.port.out.VideoStore
import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob
import com.clau.framoryxsrvmedia.domain.entity.Video
import com.clau.framoryxsrvmedia.domain.enums.ExtractionMode
import com.clau.framoryxsrvmedia.domain.enums.ImageFormat
import com.clau.framoryxsrvmedia.domain.exception.DomainValidationException
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionOptions
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import com.clau.framoryxsrvmedia.domain.valueobject.VideoSegment
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("postgres-integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["spring.autoconfigure.exclude=", "management.health.rabbit.enabled=false", "spring.datasource.hikari.maximum-pool-size=6"],
)
@AutoConfigureMetrics(export = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@ExtendWith(OutputCaptureExtension::class)
class PostgresPersistenceIntegrationTest {
    companion object {
        private val postgres = PostgreSQLContainer("postgres:18-alpine")
            .withDatabaseName("framoryx_test")
            .withUsername("integration")
            .withPassword(UUID.randomUUID().toString())
            .withStartupTimeout(Duration.ofMinutes(2))

        @JvmStatic
        @DynamicPropertySource
        fun database(registry: DynamicPropertyRegistry) {
            postgres.start()
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
        }
    }

    @Autowired
    private lateinit var integrations: IntegrationExecutor

    @Autowired
    private lateinit var videos: VideoStore

    @Autowired
    private lateinit var registrations: ExtractionRegistrationStore

    @Autowired
    private lateinit var dataSource: DataSource

    @Autowired
    private lateinit var flyway: Flyway

    @LocalServerPort
    private var port = 0

    private val mapper = JsonMapper.builder().build()

    @AfterAll
    fun stopDatabase() = postgres.stop()

    @Test
    fun `video roundtrip preserves opaque strings versions and nanosecond precision`() {
        for (version in listOf(null, "", "versão-😀")) {
            val video = video().copy(
                ownerId = " proprietário 😀 ",
                source = ObjectReference(" bucket ", "pasta/" + "á".repeat(10000), version),
                uploadedAt = Instant.parse("1969-12-31T23:59:59.123456789Z"),
                retention = Duration.ofDays(2).plusNanos(17),
            )
            videos.create(video)
            assertEquals(video, videos.findById(video.id))
            assertEquals(1, count("media_videos", "id", video.id))
        }
    }

    @Test
    fun `job roundtrip preserves ordered segments both modes and durations beyond long nanoseconds`() {
        val video = video()
        videos.create(video)
        val huge = Duration.ofSeconds(Long.MAX_VALUE - 1, 31)
        val options = ExtractionOptions(
            ExtractionMode.SAMPLING,
            listOf(VideoSegment(Duration.ZERO, Duration.ofNanos(1)), VideoSegment(huge, huge.plusNanos(1))),
            ImageFormat.PNG,
            Duration.ofSeconds(Long.MAX_VALUE - 2, 23),
        )
        val jobs = listOf(job(video).copy(options = options, requestedAt = Instant.MAX.minusSeconds(1)), job(video, ExtractionMode.ALL_FRAMES))
        jobs.forEach { job ->
            val dispatch = dispatch(job)
            registrations.register(job, dispatch, context())
            assertEquals(job, registrations.findJobById(job.id))
            assertEquals(dispatch, registrations.findDispatchByMessageId(dispatch.messageId))
            assertEquals(1, count("extraction_jobs", "id", job.id))
        }
        assertEquals(2, count("extraction_jobs", "video_id", video.id))
    }

    @Test
    fun `duplicate intent rolls back new job and segments but preserves existing registration`() {
        val video = video()
        videos.create(video)
        val first = job(video)
        val original = dispatch(first)
        registrations.register(first, original, context())
        val second = job(video)
        assertFailsWith<PersistenceConflictException> { registrations.register(second, original.copy(jobId = second.id), context()) }
        assertNull(registrations.findJobById(second.id))
        assertEquals(0, count("extraction_segments", "job_id", second.id))
        assertEquals(original, registrations.findDispatchByMessageId(original.messageId))
        assertEquals(first, registrations.findJobById(first.id))
    }

    @Test
    fun `missing video rejects registration without leaving a job or intent`() {
        val job = job(video())
        val dispatch = dispatch(job)
        assertFailsWith<PersistenceConstraintException> { registrations.register(job, dispatch, context()) }
        assertNull(registrations.findJobById(job.id))
        assertNull(registrations.findDispatchByMessageId(dispatch.messageId))
    }

    @Test
    fun `duplicate video and job never overwrite persisted data`() {
        val video = video()
        videos.create(video)
        assertFailsWith<PersistenceConflictException> { videos.create(video.copy(ownerId = "outro proprietário")) }
        assertEquals(video, videos.findById(video.id))
        val job = job(video)
        registrations.register(job, dispatch(job), context())
        val rejected = ExtractionDispatch(UUID.randomUUID().toString(), job.id)
        assertFailsWith<PersistenceConflictException> { registrations.register(job.copy(requestedBy = "outro solicitante"), rejected, context()) }
        assertEquals(job, registrations.findJobById(job.id))
        assertNull(registrations.findDispatchByMessageId(rejected.messageId))
    }

    @Test
    fun `mismatched dispatch and incompatible text or message bytes fail without writes`() {
        val video = video()
        videos.create(video)
        val job = job(video)
        assertFailsWith<IllegalArgumentException> { registrations.register(job, ExtractionDispatch("message", "other-job"), context()) }
        for (message in listOf("á".repeat(128), "nul\u0000", "surrogate\uD800")) {
            assertFailsWith<IllegalArgumentException> { registrations.register(job, ExtractionDispatch(message, job.id), context()) }
        }
        for (key in listOf("nul\u0000", "surrogate\uD800")) {
            val invalid = video().copy(source = ObjectReference("bucket", key))
            assertFailsWith<IllegalArgumentException> { videos.create(invalid) }
            assertNull(videos.findById(invalid.id))
        }
        assertNull(registrations.findJobById(job.id))
        val accepted = ExtractionDispatch("á".repeat(127) + "a", job.id)
        registrations.register(job, accepted, context())
        assertEquals(accepted, registrations.findDispatchByMessageId(accepted.messageId))
    }

    @Test
    fun `absent identities return null and persisted invalid values are revalidated`() {
        assertNull(videos.findById("unknown"))
        assertNull(registrations.findJobById("unknown"))
        assertNull(registrations.findDispatchByMessageId("unknown"))
        val video = video()
        videos.create(video)
        independentConnection { connection ->
            connection.prepareStatement("UPDATE media_videos SET retention_seconds = 0, retention_nanos = 0 WHERE id = ?").use {
                it.setString(1, video.id)
                it.executeUpdate()
            }
        }
        assertFailsWith<DomainValidationException> { videos.findById(video.id) }
    }

    @Test
    fun `migration validates and reapplying it does not recreate tables`() {
        flyway.validate()
        assertEquals(0, flyway.migrate().migrationsExecuted)
        independentConnection { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM flyway_schema_history WHERE success AND version = '1'").use {
                    assertTrue(it.next())
                    assertEquals(1, it.getInt(1))
                }
            }
        }
    }

    @Test
    fun `concurrent message identity collision commits only one complete registration`() {
        val video = video()
        videos.create(video)
        val jobs = listOf(job(video), job(video))
        val message = UUID.randomUUID().toString()
        val barrier = CyclicBarrier(2)
        val results = Executors.newFixedThreadPool(2).use { pool ->
            jobs.map { job -> pool.submit(Callable {
                barrier.await(5, TimeUnit.SECONDS)
                runCatching { registrations.register(job, ExtractionDispatch(message, job.id), context()) }
            }) }.map { it.get(10, TimeUnit.SECONDS) }
        }
        assertEquals(1, results.count { it.isSuccess })
        assertTrue(results.single { it.isFailure }.exceptionOrNull() is PersistenceConflictException)
        val winner = assertNotNull(registrations.findDispatchByMessageId(message)).jobId
        jobs.forEach { job ->
            assertEquals(if (job.id == winner) 1 else 0, count("extraction_jobs", "id", job.id))
            assertEquals(if (job.id == winner) job.options.segments.size else 0, count("extraction_segments", "job_id", job.id))
        }
    }

    @Test
    fun `actuator and Prometheus expose real PostgreSQL pool activity without credentials or SQL labels`() {
        dataSource.connection.use { connection ->
            assertEquals("PostgreSQL", connection.metaData.databaseProductName)
            assertTrue(connection.isValid(2))
            HttpClient.newHttpClient().use { client ->
                for (metric in listOf("jdbc.connections.active", "hikaricp.connections.active")) {
                    val response = get(client, "/actuator/metrics/$metric")
                    assertEquals(200, response.statusCode(), metric)
                    val body = mapper.readValue(response.body(), Map::class.java)
                    val measurements = body["measurements"] as List<*>
                    assertTrue(measurements.any { ((it as Map<*, *>)["value"] as Number).toDouble() >= 1.0 }, metric)
                }
                for (metric in listOf("jdbc.connections.idle", "jdbc.connections.max", "jdbc.connections.min", "hikaricp.connections.pending", "hikaricp.connections.acquire")) {
                    assertEquals(200, get(client, "/actuator/metrics/$metric").statusCode(), metric)
                }
                val scrape = get(client, "/actuator/prometheus")
                assertEquals(200, scrape.statusCode())
                assertTrue(scrape.body().contains("hikaricp_connections_active"))
                assertTrue(scrape.body().contains("pool=\"framoryx-media\""))
                assertTrue(!scrape.body().contains(postgres.password))
                val poolLines = scrape.body().lineSequence().filter { it.startsWith("hikaricp_") }.toList()
                for (forbidden in listOf("requestId=", "sessionId=", "sql=", "username=", "password=")) {
                    assertTrue(poolLines.none { it.contains(forbidden) }, forbidden)
                }
            }
        }
    }

    @Test
    fun `job reads share one connection even when the pool cannot supply a second one`() {
        val video = video()
        videos.create(video)
        val job = job(video)
        registrations.register(job, dispatch(job), context())
        tinyPool().use { pool ->
            val store = PostgresExtractionRegistrationStore(JdbcClient.create(pool), databaseExecutor(pool))
            assertEquals(job, store.findJobById(job.id))
            assertNull(store.findJobById("absent"))
        }
    }

    @Test
    fun `database error logs and cause messages do not include server row values`(output: CapturedOutput) {
        val marker = "registro-sensível-${UUID.randomUUID()}"
        val video = video().copy(id = marker, ownerId = marker, source = ObjectReference("bucket", marker))
        videos.create(video)
        val failure = assertFailsWith<PersistenceConflictException> { videos.create(video) }
        assertTrue(!failure.stackTraceToString().contains(marker))
        assertTrue(!output.all.contains(marker))
    }

    @Test
    fun `unavailable pool before transaction start is reported through the persistence contract`() {
        val pool = tinyPool()
        val store = PostgresVideoStore(JdbcClient.create(pool), databaseExecutor(pool))
        pool.close()
        val video = video()
        assertFailsWith<PersistenceException> { store.create(video) }
        assertEquals(0, count("media_videos", "id", video.id))
    }

    @Test
    fun `conflicting intent waits for uncommitted owner then rolls back after owner commit`() {
        val video = video()
        videos.create(video)
        val first = job(video)
        registrations.register(first, dispatch(first), context())
        val contested = UUID.randomUUID().toString()
        val loser = job(video)
        independentConnection { owner ->
            owner.autoCommit = false
            owner.prepareStatement("INSERT INTO extraction_dispatch_intents (message_id, job_id, created_at_seconds, created_at_nanos) VALUES (?, ?, ?, ?)").use {
                it.setString(1, contested)
                it.setString(2, first.id)
                it.setLong(3, first.requestedAt.epochSecond)
                it.setInt(4, first.requestedAt.nano)
                it.executeUpdate()
            }
            Executors.newSingleThreadExecutor().use { pool ->
                val waiting = pool.submit(Callable { runCatching { registrations.register(loser, ExtractionDispatch(contested, loser.id), context()) } })
                try {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    var locked = false
                    while (!locked && System.nanoTime() < deadline) {
                        locked = independentConnection { observer ->
                            observer.createStatement().use { statement ->
                                statement.executeQuery("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE '%INSERT INTO extraction_dispatch_intents%'").use {
                                    it.next()
                                    it.getInt(1) > 0
                                }
                            }
                        }
                        if (!locked) Thread.sleep(10)
                    }
                    assertTrue(locked, "A gravação concorrente deve aguardar a transação ainda não confirmada.")
                } finally {
                    owner.commit()
                }
                assertTrue(waiting.get(10, TimeUnit.SECONDS).exceptionOrNull() is PersistenceConflictException)
            }
        }
        assertEquals(first.id, assertNotNull(registrations.findDispatchByMessageId(contested)).jobId)
        assertEquals(0, count("extraction_jobs", "id", loser.id))
        assertEquals(0, count("extraction_segments", "job_id", loser.id))
    }

    private fun tinyPool() = HikariDataSource().apply {
        jdbcUrl = postgres.jdbcUrl
        username = postgres.username
        password = postgres.password
        maximumPoolSize = 1
        minimumIdle = 0
        connectionTimeout = 500
        addDataSourceProperty("logServerErrorDetail", "false")
    }

    private fun databaseExecutor(pool: HikariDataSource) = DatabaseExecutor(integrations, JdbcTransactionManager(pool))

    private fun video() = Video(" vídeo-${UUID.randomUUID()} 😀 ", "owner", ObjectReference("bucket", "video.mp4"), Instant.parse("2026-12-05T10:11:12.123456789Z"))

    private fun job(video: Video, mode: ExtractionMode = ExtractionMode.SAMPLING) = ExtractionJob(
        UUID.randomUUID().toString(), video.id, "solicitante", ExtractionOptions(
            mode,
            listOf(VideoSegment(Duration.ZERO, Duration.ofNanos(7)), VideoSegment(Duration.ofNanos(7), Duration.ofNanos(19))),
            if (mode == ExtractionMode.SAMPLING) ImageFormat.PNG else ImageFormat.JPEG,
            if (mode == ExtractionMode.SAMPLING) Duration.ofNanos(3) else Duration.ZERO,
        ), Instant.parse("2026-12-05T10:11:13.987654321Z"),
    )

    private fun context() = DispatchContext("correlation", "journal", "session")

    private fun dispatch(job: ExtractionJob) = ExtractionDispatch(UUID.randomUUID().toString(), job.id)

    private fun count(table: String, column: String, id: String): Int = independentConnection { connection ->
        connection.prepareStatement("SELECT count(*) FROM $table WHERE $column = ?").use { statement ->
            statement.setString(1, id)
            statement.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }
    }

    private fun <T> independentConnection(action: (java.sql.Connection) -> T): T =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use(action)

    private fun get(client: HttpClient, path: String): HttpResponse<String> = client.send(
        HttpRequest.newBuilder(URI("http://localhost:$port$path")).GET().build(), HttpResponse.BodyHandlers.ofString(),
    )
}
