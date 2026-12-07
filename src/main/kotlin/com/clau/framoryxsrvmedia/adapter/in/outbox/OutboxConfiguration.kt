package com.clau.framoryxsrvmedia.adapter.`in`.outbox

import com.clau.framoryxsrvmedia.adapter.observability.DurableDispatchContext
import com.clau.framoryxsrvmedia.adapter.out.broker.config.ExtractionRabbitMQProperties
import com.clau.framoryxsrvmedia.adapter.out.persistence.PostgresPersistenceConfiguration
import com.clau.framoryxsrvmedia.application.port.out.ExtractionDispatcher
import com.clau.framoryxsrvmedia.application.port.out.ExtractionOutbox
import com.clau.framoryxsrvmedia.application.port.out.ExtractionRegistrationStore
import com.clau.framoryxsrvmedia.application.port.out.VideoStore
import com.clau.framoryxsrvmedia.application.usecase.RelayExtraction
import com.clau.framoryxsrvmedia.application.usecase.SubmitExtraction
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.observation.ObservationRegistry
import io.micrometer.tracing.Tracer
import io.micrometer.tracing.propagation.Propagator
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.scheduling.annotation.EnableScheduling

@AutoConfiguration(after = [PostgresPersistenceConfiguration::class])
@ConditionalOnBean(ExtractionOutbox::class)
@EnableConfigurationProperties(OutboxRelayProperties::class)
@EnableScheduling
class OutboxConfiguration {
    @Bean
    fun durableDispatchContext(tracer: Tracer, propagator: Propagator, observations: ObservationRegistry, meters: MeterRegistry) =
        DurableDispatchContext(tracer, propagator, observations, meters)

    @Bean
    fun submitExtraction(videos: VideoStore, registrations: ExtractionRegistrationStore, context: DurableDispatchContext) =
        SubmitExtraction(videos, registrations, context)

    @Bean
    fun relayExtraction(outbox: ExtractionOutbox, dispatcher: ExtractionDispatcher, context: DurableDispatchContext,
                        properties: OutboxRelayProperties, broker: ExtractionRabbitMQProperties): RelayExtraction {
        require(properties.claimDuration > broker.confirmTimeout) { "A reserva de publicação deve superar o prazo de confirmação do broker." }
        return RelayExtraction(outbox, dispatcher, context, properties.claimDuration, properties.retryDelay)
    }

    @Bean
    @ConditionalOnProperty(prefix = "framoryx.outbox", name = ["enabled"], havingValue = "true")
    fun outboxRelayScheduler(relay: RelayExtraction) = OutboxRelayScheduler(relay)
}
