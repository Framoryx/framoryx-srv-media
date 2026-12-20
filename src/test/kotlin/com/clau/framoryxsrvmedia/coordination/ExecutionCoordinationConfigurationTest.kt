package com.clau.framoryxsrvmedia.coordination

import com.clau.framoryxsrvmedia.adapter.`in`.coordination.ExecutionCoordinationConfiguration
import com.clau.framoryxsrvmedia.adapter.`in`.coordination.ExecutionCoordinationProperties
import com.clau.framoryxsrvmedia.adapter.observability.IntegrationExecutor
import com.clau.framoryxsrvmedia.adapter.out.coordination.ConfiguredArchiveDestinationFactory
import com.clau.framoryxsrvmedia.adapter.out.persistence.DatabaseExecutor
import com.clau.framoryxsrvmedia.application.coordination.RecoveryPolicy
import com.clau.framoryxsrvmedia.application.port.out.ArchiveDestinationFactory
import com.clau.framoryxsrvmedia.application.port.out.AttemptIdGenerator
import com.clau.framoryxsrvmedia.application.port.out.ExecutionCoordinationStore
import com.clau.framoryxsrvmedia.application.usecase.RenewExtraction
import com.clau.framoryxsrvmedia.application.usecase.CompleteExtraction
import com.clau.framoryxsrvmedia.application.usecase.FailExtraction
import com.clau.framoryxsrvmedia.application.usecase.AcquireExtraction
import com.clau.framoryxsrvmedia.application.usecase.LookupExtraction
import com.clau.framoryxsrvmedia.domain.entity.ExtractionAttempt
import com.clau.framoryxsrvmedia.domain.exception.DomainValidationException
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.tracing.Tracer
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.SimpleTransactionStatus
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExecutionCoordinationConfigurationTest {
    private val runner = ApplicationContextRunner().withConfiguration(AutoConfigurations.of(ExecutionCoordinationConfiguration::class.java))
    private val configured = arrayOf("framoryx.coordination.enabled=true", "framoryx.coordination.lease-duration=45s",
        "framoryx.coordination.archive-bucket=archives", "framoryx.coordination.archive-key-prefix=jobs/")

    @Test
    fun `coordination remains disabled by default and cannot bootstrap without PostgreSQL`() {
        runner.withUserConfiguration(Dependencies::class.java).run { context ->
            assertNull(context.startupFailure)
            assertTrue(context.getBeansOfType(AcquireExtraction::class.java).isEmpty())
            assertTrue(context.getBeansOfType(LookupExtraction::class.java).isEmpty())
            assertTrue(context.getBeansOfType(RenewExtraction::class.java).isEmpty())
            assertTrue(context.getBeansOfType(CompleteExtraction::class.java).isEmpty())
            assertTrue(context.getBeansOfType(FailExtraction::class.java).isEmpty())
        }
        runner.withPropertyValues(*configured).run { context ->
            assertNull(context.startupFailure)
            assertTrue(context.getBeansOfType(ExecutionCoordinationStore::class.java).isEmpty())
        }
    }

    @Test
    fun `explicit settings assemble use cases and exclusive UUID destinations without contacting storage`() {
        runner.withUserConfiguration(Dependencies::class.java).withPropertyValues(*configured).run { context ->
            assertNull(context.startupFailure)
            assertNotNull(context.getBean(AcquireExtraction::class.java))
            assertNotNull(context.getBean(LookupExtraction::class.java))
            assertNotNull(context.getBean(RenewExtraction::class.java))
            assertNotNull(context.getBean(CompleteExtraction::class.java))
            assertNotNull(context.getBean(FailExtraction::class.java))
            val properties = context.getBean(ExecutionCoordinationProperties::class.java)
            assertEquals(Duration.ofSeconds(45), properties.leaseDuration)
            val ids = context.getBean(AttemptIdGenerator::class.java)
            val first = ids.next()
            assertEquals(4, UUID.fromString(first).version())
            assertNotEquals(first, ids.next())
            val destination = context.getBean(ArchiveDestinationFactory::class.java).create(ExtractionAttempt(first, "opaque job", Instant.EPOCH))
            assertEquals("archives", destination.bucket)
            assertEquals("jobs/$first.zip", destination.key)
            assertNull(destination.versionId)
        }
    }

    @Test
    fun `enabling requires an explicit lease and destination bucket`() {
        for (fields in listOf(emptyArray(), arrayOf("framoryx.coordination.lease-duration=30s"),
            arrayOf("framoryx.coordination.archive-bucket=archives"))) {
            runner.withUserConfiguration(Dependencies::class.java)
                .withPropertyValues("framoryx.coordination.enabled=true", *fields).run { context ->
                    assertNotNull(context.startupFailure)
                }
        }
        assertNull(ExecutionCoordinationProperties().leaseDuration)
        assertNull(ExecutionCoordinationProperties().archiveBucket)
    }

    @Test
    fun `configured lease uses positive exact milliseconds and bucket cannot be blank`() {
        for (duration in listOf(Duration.ZERO, Duration.ofMillis(-1), Duration.ofNanos(1))) {
            assertFailsWith<IllegalArgumentException> { ExecutionCoordinationProperties(true, duration, "archives") }
        }
        assertFailsWith<ArithmeticException> { ExecutionCoordinationProperties(true, Duration.ofSeconds(Long.MAX_VALUE), "archives") }
        assertFailsWith<DomainValidationException> { ExecutionCoordinationProperties(true, Duration.ofSeconds(1), " ") }
        assertFailsWith<DomainValidationException> { ConfiguredArchiveDestinationFactory(" ", "") }
        val attempt = ExtractionAttempt("attempt", "job", Instant.EPOCH)
        assertEquals("attempt.zip", ConfiguredArchiveDestinationFactory("archives", "").create(attempt).key)
    }

    @Test
    fun `recovery stays disabled by default and requires an explicit positive maximum when enabled`() {
        runner.withUserConfiguration(Dependencies::class.java).withPropertyValues(*configured).run { context ->
            assertNull(context.startupFailure)
            assertEquals(RecoveryPolicy.Disabled, context.getBean(ExecutionCoordinationProperties::class.java).recovery.policy())
        }
        runner.withUserConfiguration(Dependencies::class.java).withPropertyValues(*configured,
            "framoryx.coordination.recovery.enabled=true", "framoryx.coordination.recovery.max-attempts=3").run { context ->
            assertNull(context.startupFailure)
            assertEquals(RecoveryPolicy.Enabled(3), context.getBean(ExecutionCoordinationProperties::class.java).recovery.policy())
        }
        for (maximum in listOf(emptyArray(), arrayOf("framoryx.coordination.recovery.max-attempts=0"),
            arrayOf("framoryx.coordination.recovery.max-attempts=-2"))) {
            runner.withUserConfiguration(Dependencies::class.java)
                .withPropertyValues(*configured, "framoryx.coordination.recovery.enabled=true", *maximum).run { context ->
                    assertNotNull(context.startupFailure)
                }
        }
        assertNull(ExecutionCoordinationProperties.Recovery().maxAttempts)
        assertEquals(RecoveryPolicy.Disabled, ExecutionCoordinationProperties.Recovery(enabled = false, maxAttempts = 0).policy())
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Dependencies {
        @Bean fun jdbc(): JdbcClient = JdbcClient.create(DriverManagerDataSource())
        @Bean fun tracer(): Tracer = Tracer.NOOP
        @Bean fun meters() = SimpleMeterRegistry()
        @Bean fun database(): DatabaseExecutor = DatabaseExecutor(IntegrationExecutor(Tracer.NOOP), object : PlatformTransactionManager {
            override fun getTransaction(definition: TransactionDefinition?): TransactionStatus = SimpleTransactionStatus()
            override fun commit(status: TransactionStatus) = Unit
            override fun rollback(status: TransactionStatus) = Unit
        })
    }
}
