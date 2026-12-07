package com.clau.framoryxsrvmedia.outbox

import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContextScope
import com.clau.framoryxsrvmedia.adapter.`in`.outbox.OutboxRelayScheduler
import com.clau.framoryxsrvmedia.adapter.observability.DurableDispatchContext
import com.clau.framoryxsrvmedia.adapter.observability.IntegrationExecutor
import com.clau.framoryxsrvmedia.adapter.out.broker.config.ExtractionRabbitMQProperties
import com.clau.framoryxsrvmedia.adapter.out.broker.publisher.RabbitMQExtractionPublisher
import com.clau.framoryxsrvmedia.application.exception.MessagePublicationException
import com.clau.framoryxsrvmedia.application.exception.PersistenceException
import com.clau.framoryxsrvmedia.application.exception.PublicationFailure
import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch
import com.clau.framoryxsrvmedia.application.message.OutboxClaim
import com.clau.framoryxsrvmedia.application.message.RelayOutcome
import com.clau.framoryxsrvmedia.application.port.out.ExtractionDispatcher
import com.clau.framoryxsrvmedia.application.port.out.ExtractionOutbox
import com.clau.framoryxsrvmedia.application.port.out.VideoStore
import com.clau.framoryxsrvmedia.application.usecase.RelayExtraction
import com.clau.framoryxsrvmedia.application.usecase.SubmitExtraction
import com.clau.framoryxsrvmedia.domain.DomainFixtures
import com.clau.framoryxsrvmedia.observability.RequestContextSpanTest
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationRegistry
import io.micrometer.tracing.Tracer
import io.micrometer.tracing.propagation.Propagator
import io.opentelemetry.api.common.AttributeKey
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.slf4j.MDC
import org.springframework.amqp.rabbit.core.RabbitAdmin
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.rabbitmq.RabbitMQContainer
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("postgres-integration")
@SpringBootTest(properties = ["spring.autoconfigure.exclude=", "management.tracing.sampling.probability=1.0"])
@AutoConfigureTracing(export = true)
@Import(RequestContextSpanTest.CaptureConfiguration::class)
@ExtendWith(OutputCaptureExtension::class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OutboxFlowIntegrationTest {
    @Autowired private lateinit var submit: SubmitExtraction
    @Autowired private lateinit var relay: RelayExtraction
    @Autowired private lateinit var outbox: ExtractionOutbox
    @Autowired private lateinit var publisher: ExtractionDispatcher
    @Autowired private lateinit var contexts: DurableDispatchContext
    @Autowired private lateinit var videos: VideoStore
    @Autowired private lateinit var jdbc: JdbcClient
    @Autowired private lateinit var template: RabbitTemplate
    @Autowired private lateinit var properties: ExtractionRabbitMQProperties
    @Autowired private lateinit var tracer: Tracer
    @Autowired private lateinit var propagator: Propagator
    @Autowired private lateinit var observations: ObservationRegistry
    @Autowired private lateinit var meters: MeterRegistry
    @Autowired private lateinit var mapper: JsonMapper
    @Autowired private lateinit var integrations: IntegrationExecutor
    @Autowired private lateinit var application: ApplicationContext
    @Autowired private lateinit var spans: RequestContextSpanTest.CapturedSpans

    @BeforeEach
    fun reset() {
        jdbc.sql("TRUNCATE media_videos, extraction_jobs, extraction_segments, extraction_dispatch_intents CASCADE").update()
        application.getBean(RabbitAdmin::class.java).purgeQueue(properties.queue)
        MDC.clear()
        videos.create(DomainFixtures.video)
    }

    @Test
    fun `durable context survives closed origin and relay restores unrelated caller scopes`(output: CapturedOutput) {
        val dispatch = ExtractionDispatch(UUID.randomUUID().toString(), DomainFixtures.job.id)
        val origin = tracer.nextSpan().name("origin-submit").start()
        val original = RequestContext("original-request", "journey-correlation", "journey-session", "journey-journal")
        try {
            tracer.withSpan(origin).use { RequestContextScope(original).use { submit.submit(DomainFixtures.job, dispatch) } }
        } finally { origin.end() }
        assertNull(RequestContext.current())
        assertNull(tracer.currentSpan())
        val restartedScope = DurableDispatchContext(tracer, propagator, observations, meters)
        val restartedRelay = RelayExtraction(outbox, publisher, restartedScope, Duration.ofSeconds(30), Duration.ofSeconds(5))
        val unrelated = RequestContext("other-request", "other-correlation", "other-session", "other-journal")
        val unrelatedObservation = Observation.start("unrelated-caller", observations)
        try {
            unrelatedObservation.openScope().use {
                val previousSpan = assertNotNull(tracer.currentSpan()).context().spanId()
                RequestContextScope(unrelated).use {
                    assertEquals(RelayOutcome.PUBLISHED, restartedRelay.relayOne())
                    assertEquals(unrelated, RequestContext.current())
                    assertEquals(previousSpan, tracer.currentSpan()?.context()?.spanId())
                    assertEquals(unrelatedObservation, observations.currentObservation)
                }
            }
        } finally { unrelatedObservation.stop() }
        val received = assertNotNull(template.receive(properties.queue, 5_000))
        assertEquals(dispatch.messageId, received.messageProperties.messageId)
        assertEquals(mapOf("schemaVersion" to 1, "jobId" to dispatch.jobId), mapper.readValue(received.body, Map::class.java))
        val headers = received.messageProperties.headers
        assertEquals(original.correlationId, headers["x-correlation-id"])
        assertEquals(original.journalId, headers["x-journal-id"])
        assertEquals(original.sessionId, headers["x-session-id"])
        assertEquals(origin.context().traceId(), headers["traceparent"].toString().split("-")[1])
        assertFalse(headers.keys.any { it.equals("x-request-id", ignoreCase = true) })
        val finished = spans.await(1) { it.name == "outbox.publish" && it.attributes.get(AttributeKey.stringKey("messageId")) == dispatch.messageId }.single()
        assertEquals(origin.context().traceId(), finished.traceId)
        assertEquals(origin.context().spanId(), finished.parentSpanId)
        assertEquals(original.correlationId, finished.attributes.get(AttributeKey.stringKey("correlationId")))
        assertEquals(original.journalId, finished.attributes.get(AttributeKey.stringKey("journalId")))
        assertEquals(original.sessionId, finished.attributes.get(AttributeKey.stringKey("sessionId")))
        val localRequest = assertNotNull(finished.attributes.get(AttributeKey.stringKey("requestId")))
        assertNotEquals(original.requestId, localRequest)
        val event = records(output.all, dispatch.messageId).single()
        assertEquals(localRequest, event["requestId"])
        assertEquals(finished.traceId, event["traceId"])
        assertEquals(finished.spanId, event["spanId"])
        assertEquals("published", event["event.outcome"])
        assertNotNull(event["duration_ms"])
        assertTrue(meters.find("framoryx.app.outbox.attempt").tag("outcome", "published").timer()!!.count() >= 1)
        assertEquals(RelayOutcome.EMPTY, relay.relayOne())
        val integrationRecords = output.all.lineSequence().filter { it.startsWith("{") }
            .mapNotNull { runCatching { mapper.readValue(it, Map::class.java) }.getOrNull() }
        assertFalse(integrationRecords.any { it["integration.operation"] == "claim-extraction-dispatch" && it["level"] == "INFO" })
        assertTrue(jdbc.sql("SELECT published_at IS NOT NULL FROM extraction_dispatch_intents WHERE message_id = :id")
            .param("id", dispatch.messageId).query(Boolean::class.java).single())
        assertTrue(application.getBeansOfType(OutboxRelayScheduler::class.java).isEmpty())
        assertNull(RequestContext.current())
        assertNull(tracer.currentSpan())
    }

    @Test
    fun `unknown confirmation retries stable identity and permits duplicate broker deliveries`() {
        val dispatch = register()
        val uncertain = ExtractionDispatcher {
            publisher.dispatch(it)
            throw MessagePublicationException(PublicationFailure.UNKNOWN, "Confirmação perdida após envio.")
        }
        val attempt = RelayExtraction(outbox, uncertain, contexts, Duration.ofSeconds(30), Duration.ofSeconds(5))
        assertEquals(RelayOutcome.RETRY_SCHEDULED, attempt.relayOne())
        assertEquals(RelayOutcome.EMPTY, relay.relayOne())
        makeReady()
        assertEquals(RelayOutcome.PUBLISHED, relay.relayOne())
        repeat(2) { assertEquals(dispatch.messageId, assertNotNull(template.receive(properties.queue, 5_000)).messageProperties.messageId) }
        assertNull(template.receive(properties.queue, 100))
        assertEquals(2L, jdbc.sql("SELECT delivery_attempts FROM extraction_dispatch_intents").query(Long::class.java).single())
    }

    @Test
    fun `lost database acknowledgement after broker ACK is reconciled by lease recovery without assuming delivery loss`() {
        val dispatch = register()
        val uncertainStore = object : ExtractionOutbox by outbox {
            override fun published(claim: OutboxClaim): Boolean = throw PersistenceException("Confirmação do banco indisponível.")
        }
        val attempt = RelayExtraction(uncertainStore, publisher, contexts, Duration.ofSeconds(30), Duration.ofSeconds(5))
        assertFailsWith<PersistenceException> { attempt.relayOne() }
        assertEquals(RelayOutcome.EMPTY, relay.relayOne())
        jdbc.sql("UPDATE extraction_dispatch_intents SET lease_until = clock_timestamp() - INTERVAL '1 second'").update()
        assertEquals(RelayOutcome.PUBLISHED, relay.relayOne())
        repeat(2) { assertEquals(dispatch.messageId, assertNotNull(template.receive(properties.queue, 5_000)).messageProperties.messageId) }
    }

    @Test
    fun `real mandatory return schedules retry without marking published`() {
        register()
        val unroutable = RabbitMQExtractionPublisher(template, properties.copy(routingKey = "missing.${UUID.randomUUID()}"), mapper, integrations)
        val attempt = RelayExtraction(outbox, unroutable, contexts, Duration.ofSeconds(30), Duration.ofSeconds(5))
        assertEquals(RelayOutcome.RETRY_SCHEDULED, attempt.relayOne())
        assertEquals("UNROUTABLE", jdbc.sql("SELECT last_failure FROM extraction_dispatch_intents").query(String::class.java).single())
        assertTrue(jdbc.sql("SELECT published_at IS NULL AND claim_token IS NULL FROM extraction_dispatch_intents").query(Boolean::class.java).single())
        assertNull(RequestContext.current())
        assertNull(tracer.currentSpan())
    }

    private fun register(): ExtractionDispatch {
        val dispatch = ExtractionDispatch(UUID.randomUUID().toString(), DomainFixtures.job.id)
        RequestContextScope(RequestContext("origin", "correlation", "session", "journal")).use { submit.submit(DomainFixtures.job, dispatch) }
        return dispatch
    }

    private fun makeReady() {
        jdbc.sql("UPDATE extraction_dispatch_intents SET available_at = clock_timestamp()").update()
    }

    private fun records(output: String, messageId: String): List<Map<*, *>> = output.lineSequence()
        .filter { it.startsWith("{") }
        .mapNotNull { runCatching { mapper.readValue(it, Map::class.java) }.getOrNull() }
        .filter { it["messageId"] == messageId && it["event"] == "outbox.attempt.completed" }.toList()

    companion object {
        private val topology = "framoryx.outbox.${UUID.randomUUID()}"
        private val postgres = PostgreSQLContainer("postgres:18-alpine").withDatabaseName("outbox_test")
            .withUsername("integration").withPassword(UUID.randomUUID().toString())
        private val rabbit = RabbitMQContainer("rabbitmq:4.4.1-management-alpine")
            .withAdminUser("integration").withAdminPassword(UUID.randomUUID().toString())

        @JvmStatic
        @DynamicPropertySource
        fun services(registry: DynamicPropertyRegistry) {
            postgres.start()
            rabbit.start()
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
            registry.add("spring.rabbitmq.host", rabbit::getHost)
            registry.add("spring.rabbitmq.port", rabbit::getAmqpPort)
            registry.add("spring.rabbitmq.username", rabbit::getAdminUsername)
            registry.add("spring.rabbitmq.password", rabbit::getAdminPassword)
            registry.add("framoryx.rabbitmq.extraction.queue") { "$topology.requests" }
            registry.add("framoryx.rabbitmq.extraction.exchange") { "$topology.exchange" }
        }

        @JvmStatic
        @AfterAll
        fun stop() { rabbit.stop(); postgres.stop() }
    }
}
