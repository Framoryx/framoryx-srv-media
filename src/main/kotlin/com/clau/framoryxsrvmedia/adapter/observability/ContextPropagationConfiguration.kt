package com.clau.framoryxsrvmedia.adapter.observability

import io.github.resilience4j.common.bulkhead.configuration.ThreadPoolBulkheadConfigCustomizer
import io.micrometer.context.ContextRegistry
import io.micrometer.context.ContextSnapshotFactory
import io.micrometer.observation.ObservationRegistry
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor
import io.micrometer.tracing.Tracer
import io.micrometer.tracing.contextpropagation.ObservationAwareSpanThreadLocalAccessor
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.task.TaskDecorator

@Configuration(proxyBeanMethods = false)
class ContextPropagationConfiguration {
    @Bean
    fun requestContextSnapshotFactory(registry: ObservationRegistry, tracer: Tracer): ContextSnapshotFactory =
        ContextSnapshotFactory.builder()
            .contextRegistry(
                ContextRegistry()
                    .registerThreadLocalAccessor(ObservationThreadLocalAccessor(registry))
                    .registerThreadLocalAccessor(ObservationAwareSpanThreadLocalAccessor(registry, tracer)),
            )
            .clearMissing(true)
            .build()

    @Bean
    fun requestContextTaskDecorator(
        @Qualifier("requestContextSnapshotFactory") factory: ContextSnapshotFactory,
    ): TaskDecorator = RequestContextTaskDecorator(factory)

    @Bean
    fun threadPoolBulkheadContextCustomizer(
        @Qualifier("requestContextSnapshotFactory") factory: ContextSnapshotFactory,
    ): ThreadPoolBulkheadConfigCustomizer =
        ThreadPoolBulkheadConfigCustomizer.of("default") { builder ->
            builder.contextPropagator(BulkheadContextPropagator(factory))
        }
}
