package com.clau.framoryxsrvmedia.adapter.out.persistence

import com.clau.framoryxsrvmedia.adapter.observability.IntegrationExecutor
import com.clau.framoryxsrvmedia.application.port.out.ExtractionOutbox
import com.clau.framoryxsrvmedia.application.port.out.ExtractionRegistrationStore
import com.clau.framoryxsrvmedia.application.port.out.VideoStore
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.jdbc.autoconfigure.JdbcClientAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager

@AutoConfiguration(after = [JdbcClientAutoConfiguration::class])
@ConditionalOnBean(JdbcClient::class)
class PostgresPersistenceConfiguration {
    @Bean
    fun databaseExecutor(integrations: IntegrationExecutor, transactions: PlatformTransactionManager) =
        DatabaseExecutor(integrations, transactions)

    @Bean
    fun extractionOutbox(jdbc: JdbcClient, database: DatabaseExecutor): ExtractionOutbox =
        PostgresExtractionOutbox(jdbc, database)

    @Bean
    fun videoStore(jdbc: JdbcClient, database: DatabaseExecutor): VideoStore = PostgresVideoStore(jdbc, database)

    @Bean
    fun extractionRegistrationStore(jdbc: JdbcClient, database: DatabaseExecutor): ExtractionRegistrationStore =
        PostgresExtractionRegistrationStore(jdbc, database)
}
