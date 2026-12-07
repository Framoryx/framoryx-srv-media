package com.clau.framoryxsrvmedia.persistence

import com.clau.framoryxsrvmedia.adapter.observability.IntegrationExecutor
import com.clau.framoryxsrvmedia.adapter.out.persistence.DatabaseExecutor
import com.clau.framoryxsrvmedia.adapter.out.persistence.PostgresExtractionOutbox
import com.clau.framoryxsrvmedia.application.exception.PublicationFailure
import com.clau.framoryxsrvmedia.application.message.DispatchContext
import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch
import com.clau.framoryxsrvmedia.application.port.out.ExtractionOutbox
import com.clau.framoryxsrvmedia.application.port.out.ExtractionRegistrationStore
import com.clau.framoryxsrvmedia.application.port.out.VideoStore
import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob
import com.clau.framoryxsrvmedia.domain.entity.Video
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
import org.springframework.transaction.support.TransactionTemplate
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("postgres-integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(properties = ["spring.autoconfigure.exclude=", "management.health.rabbit.enabled=false"])
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PostgresOutboxIntegrationTest {
    companion object {
        private val postgres = PostgreSQLContainer("postgres:18-alpine")
            .withDatabaseName("framoryx_outbox_test")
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
    private lateinit var outbox: ExtractionOutbox

    @Autowired
    private lateinit var registrations: ExtractionRegistrationStore

    @Autowired
    private lateinit var videos: VideoStore

    @Autowired
    private lateinit var dataSource: DataSource

    private val context = DispatchContext(
        " correlação 😀 ", "journal", "session",
        "00-0123456789abcdef0123456789abcdef-0123456789abcdef-01", "vendor=value",
    )
    private val lease = Duration.ofSeconds(30)

    @BeforeEach
    fun clearRegistrations() {
        jdbc().sql("TRUNCATE media_videos CASCADE").update()
    }

    @AfterAll
    fun stopDatabase() = postgres.stop()

    @Test
    fun `registration commits durable context visible outside its database connection`() {
        val dispatch = register()
        independent { connection ->
            connection.prepareStatement("SELECT correlation_id, journal_id, session_id, traceparent, tracestate FROM extraction_dispatch_intents WHERE message_id = ?").use { statement ->
                statement.setString(1, dispatch.messageId)
                statement.executeQuery().use { row ->
                    assertTrue(row.next())
                    assertEquals(context.correlationId, row.getString(1))
                    assertEquals(context.journalId, row.getString(2))
                    assertEquals(context.sessionId, row.getString(3))
                    assertEquals(context.traceparent, row.getString(4))
                    assertEquals(context.tracestate, row.getString(5))
                }
            }
        }
        val claimed = assertNotNull(outbox.claim(lease))
        assertEquals(dispatch, claimed.dispatch)
        assertEquals(context, claimed.context)
        assertNull(outbox.claim(lease))
        assertEquals(1L, attempts(dispatch))
    }

    @Test
    fun `acknowledgement marks published exactly once and removes eligibility`() {
        register()
        val claimed = assertNotNull(outbox.claim(lease))
        assertTrue(outbox.published(claimed))
        assertFalse(outbox.published(claimed))
        assertFalse(outbox.retry(claimed, PublicationFailure.UNKNOWN, Duration.ofSeconds(1)))
        assertNull(outbox.claim(lease))
        assertEquals(1, jdbc().sql("SELECT count(*) FROM extraction_dispatch_intents WHERE published_at IS NOT NULL AND claim_token IS NULL AND lease_until IS NULL").query(Int::class.java).single())
    }

    @Test
    fun `all publication failures defer same message without claiming successful publication`() {
        for (failure in PublicationFailure.entries) {
            val dispatch = register()
            val first = assertNotNull(outbox.claim(lease))
            assertEquals(dispatch, first.dispatch)
            assertTrue(outbox.retry(first, failure, Duration.ofHours(1)))
            assertNull(outbox.claim(lease))
            assertEquals(failure.name, jdbc().sql("SELECT last_failure FROM extraction_dispatch_intents WHERE message_id = :message").param("message", dispatch.messageId).query(String::class.java).single())
            makeReady(dispatch)
            val next = assertNotNull(outbox.claim(lease))
            assertEquals(dispatch, next.dispatch)
            assertEquals(context, next.context)
            assertTrue(next.token != first.token)
            assertEquals(2L, attempts(dispatch))
            assertTrue(outbox.published(next))
        }
    }

    @Test
    fun `expired and replaced claims cannot modify the newer publisher state`() {
        val dispatch = register()
        val stale = assertNotNull(outbox.claim(lease))
        expire(dispatch)
        assertFalse(outbox.published(stale))
        assertFalse(outbox.retry(stale, PublicationFailure.UNKNOWN, Duration.ofSeconds(1)))
        val current = assertNotNull(outbox.claim(lease))
        assertFalse(outbox.published(stale))
        assertFalse(outbox.retry(stale, PublicationFailure.NOT_SENT, Duration.ofSeconds(1)))
        assertTrue(outbox.published(current))
        assertEquals(2L, attempts(dispatch))
    }

    @Test
    fun `parallel claims commit separate ownership without holding a database connection`() {
        val expected = (1..6).map { register().messageId }.toSet()
        val barrier = CyclicBarrier(expected.size)
        val claims = Executors.newFixedThreadPool(expected.size).use { pool ->
            expected.map { pool.submit(Callable {
                barrier.await(5, TimeUnit.SECONDS)
                assertNotNull(outbox.claim(lease))
            }) }.map { it.get(15, TimeUnit.SECONDS) }
        }
        assertEquals(expected, claims.map { it.dispatch.messageId }.toSet())
        assertEquals(expected.size, claims.map { it.token }.toSet().size)
        assertNull(outbox.claim(lease))
        claims.forEach { assertTrue(outbox.published(it)) }
    }

    @Test
    fun `locked oldest row is skipped without waiting for its transaction`() {
        val locked = register()
        val available = register()
        independent { owner ->
            owner.autoCommit = false
            owner.prepareStatement("SELECT message_id FROM extraction_dispatch_intents WHERE message_id = ? FOR UPDATE").use { statement ->
                statement.setString(1, locked.messageId)
                statement.executeQuery().use { assertTrue(it.next()) }
            }
            Executors.newSingleThreadExecutor().use { pool ->
                val claimed = pool.submit(Callable { outbox.claim(lease) }).get(5, TimeUnit.SECONDS)
                assertEquals(available, assertNotNull(claimed).dispatch)
                assertTrue(outbox.published(claimed))
            }
            owner.rollback()
        }
        assertEquals(locked, assertNotNull(outbox.claim(lease)).dispatch)
    }

    @Test
    fun `invalid technical durations never acquire or change a claim`() {
        val invalid = listOf(Duration.ZERO, Duration.ofMillis(-1), Duration.ofNanos(1), Duration.ofSeconds(Long.MAX_VALUE))
        val dispatch = register()
        invalid.forEach { value -> assertFailsWith<IllegalArgumentException> { outbox.claim(value) } }
        assertEquals(0L, attempts(dispatch))
        val claim = assertNotNull(outbox.claim(lease))
        invalid.forEach { value -> assertFailsWith<IllegalArgumentException> { outbox.retry(claim, PublicationFailure.UNKNOWN, value) } }
        assertTrue(outbox.published(claim))
    }

    @Test
    fun `legacy rows without durable context stay blocked after migration`() {
        val schema = "migration_${UUID.randomUUID().toString().replace("-", "")}"
        val configuration = Flyway.configure().dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            .schemas(schema).defaultSchema(schema)
        assertEquals(1, configuration.target("1").load().migrate().migrationsExecuted)
        independent { connection ->
            connection.createStatement().use { statement ->
                statement.execute("INSERT INTO $schema.media_videos VALUES ('video', 'owner', 'bucket', 'key', NULL, 0, 0, 1, 0)")
                statement.execute("INSERT INTO $schema.extraction_jobs VALUES ('job', 'video', 'owner', 0, 0, 'all_frames', 'png', 0, 0)")
                statement.execute("INSERT INTO $schema.extraction_dispatch_intents VALUES ('message', 'job', 0, 0)")
            }
        }
        assertEquals(1, configuration.target("latest").load().migrate().migrationsExecuted)
        independent { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM $schema.extraction_dispatch_intents WHERE message_id = 'message' AND context_version IS NULL AND correlation_id IS NULL AND published_at IS NULL").use {
                    assertTrue(it.next())
                    assertEquals(1, it.getInt(1))
                }
                statement.execute("DROP SCHEMA $schema CASCADE")
            }
        }
        val dispatch = register()
        jdbc().sql("UPDATE extraction_dispatch_intents SET context_version = NULL, correlation_id = NULL, journal_id = NULL, session_id = NULL, traceparent = NULL, tracestate = NULL WHERE message_id = :message")
            .param("message", dispatch.messageId).update()
        assertNull(outbox.claim(lease))
        assertEquals(0L, attempts(dispatch))
    }

    @Test
    fun `claim and publication commit when pool connections disable auto commit`() {
        val dispatch = register()
        HikariDataSource().apply {
            jdbcUrl = postgres.jdbcUrl
            username = postgres.username
            password = postgres.password
            isAutoCommit = false
            maximumPoolSize = 1
            minimumIdle = 0
            addDataSourceProperty("logServerErrorDetail", "false")
        }.use { pool ->
            val adapter = PostgresExtractionOutbox(
                JdbcClient.create(pool), DatabaseExecutor(integrations, JdbcTransactionManager(pool)),
            )
            val claimed = assertNotNull(adapter.claim(lease))
            assertEquals(dispatch, claimed.dispatch)
            assertEquals(1L, attempts(dispatch))
            assertTrue(adapter.published(claimed))
            independent { connection ->
                connection.prepareStatement("SELECT published_at, claim_token, lease_until FROM extraction_dispatch_intents WHERE message_id = ?").use { statement ->
                    statement.setString(1, dispatch.messageId)
                    statement.executeQuery().use { row ->
                        assertTrue(row.next())
                        assertNotNull(row.getTimestamp("published_at"))
                        assertNull(row.getObject("claim_token"))
                        assertNull(row.getTimestamp("lease_until"))
                    }
                }
            }
        }
    }

    @Test
    fun `outbox rejects ambient transactions before claiming or transitioning ownership`() {
        val dispatch = register()
        val transactions = TransactionTemplate(JdbcTransactionManager(dataSource))
        transactions.executeWithoutResult {
            assertFailsWith<IllegalStateException> { outbox.claim(lease) }
        }
        assertEquals(0L, attempts(dispatch))
        val claimed = assertNotNull(outbox.claim(lease))
        transactions.executeWithoutResult {
            assertFailsWith<IllegalStateException> { outbox.published(claimed) }
            assertFailsWith<IllegalStateException> { outbox.retry(claimed, PublicationFailure.UNKNOWN, Duration.ofSeconds(1)) }
        }
        assertEquals(1L, attempts(dispatch))
        assertTrue(outbox.published(claimed))
    }

    @Test
    fun `database constraints reject invalid versioned context before claim mapping`() {
        val dispatch = register()
        val invalid = listOf(
            "correlation_id" to "\u0085",
            "journal_id" to "\u2003",
            "session_id" to "\n",
            "traceparent" to "00-00000000000000000000000000000000-0123456789abcdef-01",
            "traceparent" to "00-0123456789abcdef0123456789abcdef-0000000000000000-01",
            "traceparent" to "00-0123456789ABCDEF0123456789abcdef-0123456789abcdef-01",
            "tracestate" to " ",
            "tracestate" to "vendor=\u0085",
            "tracestate" to "a".repeat(513),
        )
        invalid.forEach { (column, value) ->
            assertFailsWith<DataIntegrityViolationException> {
                jdbc().sql("UPDATE extraction_dispatch_intents SET $column = :value WHERE message_id = :message")
                    .param("value", value).param("message", dispatch.messageId).update()
            }
        }
        assertEquals(context, assertNotNull(outbox.claim(lease)).context)
    }

    @Test
    fun `ownership token for a different row cannot confirm a dispatch`() {
        register()
        val first = assertNotNull(outbox.claim(lease))
        register()
        val second = assertNotNull(outbox.claim(lease))
        assertFalse(outbox.published(first.copy(token = second.token)))
        assertTrue(outbox.published(first))
        assertTrue(outbox.published(second))
    }

    private fun register(): ExtractionDispatch {
        val video = Video(UUID.randomUUID().toString(), "owner", ObjectReference("bucket", "video.mp4"), Instant.now())
        videos.create(video)
        val job = ExtractionJob(UUID.randomUUID().toString(), video.id, "requester", ExtractionOptions(
            ExtractionMode.SAMPLING, listOf(VideoSegment(Duration.ZERO, Duration.ofSeconds(10))), ImageFormat.PNG, Duration.ofSeconds(1),
        ), Instant.now())
        val dispatch = ExtractionDispatch(UUID.randomUUID().toString(), job.id)
        registrations.register(job, dispatch, context)
        return dispatch
    }

    private fun expire(dispatch: ExtractionDispatch) {
        jdbc().sql("UPDATE extraction_dispatch_intents SET lease_until = clock_timestamp() - INTERVAL '1 second' WHERE message_id = :message")
            .param("message", dispatch.messageId).update()
    }

    private fun makeReady(dispatch: ExtractionDispatch) {
        jdbc().sql("UPDATE extraction_dispatch_intents SET available_at = clock_timestamp() - INTERVAL '1 second' WHERE message_id = :message")
            .param("message", dispatch.messageId).update()
    }

    private fun attempts(dispatch: ExtractionDispatch): Long = jdbc().sql("SELECT delivery_attempts FROM extraction_dispatch_intents WHERE message_id = :message")
        .param("message", dispatch.messageId).query(Long::class.java).single()

    private fun jdbc() = JdbcClient.create(dataSource)

    private fun <T> independent(action: (java.sql.Connection) -> T): T =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use(action)
}
