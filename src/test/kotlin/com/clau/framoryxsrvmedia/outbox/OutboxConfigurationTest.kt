package com.clau.framoryxsrvmedia.outbox

import com.clau.framoryxsrvmedia.adapter.`in`.outbox.OutboxConfiguration
import com.clau.framoryxsrvmedia.adapter.`in`.outbox.OutboxRelayProperties
import com.clau.framoryxsrvmedia.adapter.`in`.outbox.OutboxRelayScheduler
import com.clau.framoryxsrvmedia.adapter.out.broker.config.ExtractionRabbitMQProperties
import com.clau.framoryxsrvmedia.application.exception.PublicationFailure
import com.clau.framoryxsrvmedia.application.message.DispatchContext
import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch
import com.clau.framoryxsrvmedia.application.message.OutboxClaim
import com.clau.framoryxsrvmedia.application.port.out.ExtractionDispatcher
import com.clau.framoryxsrvmedia.application.port.out.ExtractionOutbox
import com.clau.framoryxsrvmedia.application.port.out.ExtractionRegistrationStore
import com.clau.framoryxsrvmedia.application.port.out.VideoStore
import com.clau.framoryxsrvmedia.application.usecase.RelayExtraction
import com.clau.framoryxsrvmedia.application.usecase.SubmitExtraction
import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob
import com.clau.framoryxsrvmedia.domain.entity.Video
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.ObservationRegistry
import io.micrometer.tracing.Tracer
import io.micrometer.tracing.propagation.Propagator
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.boot.test.context.TestConfiguration
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OutboxConfigurationTest {
    private val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(OutboxConfiguration::class.java))

    @Test
    fun `outbox use cases and scheduler are absent without persistence`() {
        runner.run { context ->
            assertNull(context.startupFailure)
            assertTrue(context.getBeansOfType(SubmitExtraction::class.java).isEmpty())
            assertTrue(context.getBeansOfType(RelayExtraction::class.java).isEmpty())
            assertTrue(context.getBeansOfType(OutboxRelayScheduler::class.java).isEmpty())
        }
    }

    @Test
    fun `default configuration provides use cases without starting automatic publication`() {
        runner.withUserConfiguration(Dependencies::class.java).run { context ->
            assertNull(context.startupFailure)
            assertNotNull(context.getBean(SubmitExtraction::class.java))
            assertNotNull(context.getBean(RelayExtraction::class.java))
            assertFalse(context.getBean(OutboxRelayProperties::class.java).enabled)
            assertTrue(context.getBeansOfType(OutboxRelayScheduler::class.java).isEmpty())
        }
    }

    @Test
    fun `explicit activation registers scheduler with externally supplied durations`() {
        runner.withUserConfiguration(Dependencies::class.java).withPropertyValues(
            "framoryx.outbox.enabled=true", "framoryx.outbox.poll-interval=3s",
            "framoryx.outbox.claim-duration=40s", "framoryx.outbox.retry-delay=8s",
        ).run { context ->
            assertNull(context.startupFailure)
            assertEquals(1, context.getBeansOfType(OutboxRelayScheduler::class.java).size)
            val properties = context.getBean(OutboxRelayProperties::class.java)
            assertEquals(Duration.ofSeconds(3), properties.pollInterval)
            assertEquals(Duration.ofSeconds(40), properties.claimDuration)
            assertEquals(Duration.ofSeconds(8), properties.retryDelay)
        }
    }

    @Test
    fun `claim deadline must exceed broker confirmation deadline even when scheduler is disabled`() {
        for (claim in listOf("5s", "10s")) {
            runner.withUserConfiguration(Dependencies::class.java)
                .withPropertyValues("framoryx.outbox.claim-duration=$claim").run { context ->
                    val failure = assertNotNull(context.startupFailure)
                    assertTrue(generateSequence(failure) { it.cause }.last() is IllegalArgumentException)
                }
        }
    }

    @Test
    fun `every operational duration must be positive and precise in milliseconds`() {
        for (invalid in listOf(Duration.ZERO, Duration.ofMillis(-1), Duration.ofNanos(1), Duration.ofNanos(1_000_001))) {
            assertFailsWith<IllegalArgumentException> { OutboxRelayProperties(pollInterval = invalid) }
            assertFailsWith<IllegalArgumentException> { OutboxRelayProperties(claimDuration = invalid) }
            assertFailsWith<IllegalArgumentException> { OutboxRelayProperties(retryDelay = invalid) }
        }
        assertFailsWith<ArithmeticException> { OutboxRelayProperties(pollInterval = Duration.ofSeconds(Long.MAX_VALUE)) }
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Dependencies {
        @Bean fun outbox(): ExtractionOutbox = object : ExtractionOutbox {
            override fun claim(lease: Duration): OutboxClaim? = null
            override fun published(claim: OutboxClaim): Boolean = error("Nenhuma intenção disponível")
            override fun retry(claim: OutboxClaim, failure: PublicationFailure, delay: Duration): Boolean = error("Nenhuma intenção disponível")
        }
        @Bean fun dispatcher() = ExtractionDispatcher { error("Nenhuma intenção disponível") }
        @Bean fun registrations(): ExtractionRegistrationStore = object : ExtractionRegistrationStore {
            override fun register(job: ExtractionJob, dispatch: ExtractionDispatch, context: DispatchContext) = error("Não solicitado")
            override fun findJobById(id: String): ExtractionJob? = null
            override fun findDispatchByMessageId(messageId: String): ExtractionDispatch? = null
        }
        @Bean fun videos(): VideoStore = object : VideoStore {
            override fun create(video: Video) = error("Não solicitado")
            override fun findById(id: String): Video? = null
        }
        @Bean fun tracer(): Tracer = Tracer.NOOP
        @Bean fun propagator(): Propagator = Propagator.NOOP
        @Bean fun observations(): ObservationRegistry = ObservationRegistry.create()
        @Bean fun meters() = SimpleMeterRegistry()
        @Bean fun brokerProperties() = ExtractionRabbitMQProperties()
    }
}
