package com.clau.framoryxsrvmedia.adapter.`in`.coordination

import com.clau.framoryxsrvmedia.adapter.observability.ObservedCoordination
import com.clau.framoryxsrvmedia.adapter.out.coordination.ConfiguredArchiveDestinationFactory
import com.clau.framoryxsrvmedia.adapter.out.persistence.DatabaseExecutor
import com.clau.framoryxsrvmedia.adapter.out.persistence.PostgresExecutionCoordinationStore
import com.clau.framoryxsrvmedia.adapter.out.persistence.PostgresPersistenceConfiguration
import com.clau.framoryxsrvmedia.application.port.out.ArchiveDestinationFactory
import com.clau.framoryxsrvmedia.application.port.out.AttemptIdGenerator
import com.clau.framoryxsrvmedia.application.port.out.CoordinationObserver
import com.clau.framoryxsrvmedia.application.port.out.ExecutionCoordinationStore
import com.clau.framoryxsrvmedia.application.usecase.RenewExtraction
import com.clau.framoryxsrvmedia.application.usecase.CompleteExtraction
import com.clau.framoryxsrvmedia.application.usecase.FailExtraction
import com.clau.framoryxsrvmedia.application.usecase.AcquireExtraction
import com.clau.framoryxsrvmedia.application.usecase.LookupExtraction
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.tracing.Tracer
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID

@AutoConfiguration(after = [PostgresPersistenceConfiguration::class])
@ConditionalOnBean(DatabaseExecutor::class)
@ConditionalOnProperty(prefix = "framoryx.coordination", name = ["enabled"], havingValue = "true")
@EnableConfigurationProperties(ExecutionCoordinationProperties::class)
class ExecutionCoordinationConfiguration {
    @Bean
    fun executionCoordinationStore(jdbc: JdbcClient, database: DatabaseExecutor): ExecutionCoordinationStore =
        PostgresExecutionCoordinationStore(jdbc, database)

    @Bean
    fun coordinationObserver(tracer: Tracer, meters: MeterRegistry): CoordinationObserver = ObservedCoordination(tracer, meters)

    @Bean
    fun attemptIdGenerator() = AttemptIdGenerator { UUID.randomUUID().toString() }

    @Bean
    fun archiveDestinationFactory(properties: ExecutionCoordinationProperties): ArchiveDestinationFactory =
        ConfiguredArchiveDestinationFactory(requireNotNull(properties.archiveBucket), properties.archiveKeyPrefix)

    @Bean
    fun acquireExtraction(store: ExecutionCoordinationStore, destinations: ArchiveDestinationFactory,
                          ids: AttemptIdGenerator, observer: CoordinationObserver, properties: ExecutionCoordinationProperties) =
        AcquireExtraction(store, destinations, ids, observer, requireNotNull(properties.leaseDuration), properties.recovery.policy())

    @Bean
    fun renewExtraction(store: ExecutionCoordinationStore, observer: CoordinationObserver, properties: ExecutionCoordinationProperties) =
        RenewExtraction(store, observer, requireNotNull(properties.leaseDuration))

    @Bean
    fun completeExtraction(store: ExecutionCoordinationStore, observer: CoordinationObserver) = CompleteExtraction(store, observer)

    @Bean
    fun failExtraction(store: ExecutionCoordinationStore, observer: CoordinationObserver) = FailExtraction(store, observer)

    @Bean
    fun lookupExtraction(store: ExecutionCoordinationStore, observer: CoordinationObserver) = LookupExtraction(store, observer)
}
