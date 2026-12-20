package com.clau.framoryxsrvmedia.coordination

import com.clau.framoryxsrvmedia.adapter.`in`.coordination.CoordinationHttpConfiguration
import com.clau.framoryxsrvmedia.adapter.`in`.coordination.CoordinationHttpProperties
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.context.runner.WebApplicationContextRunner
import org.springframework.context.annotation.Bean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoordinationHttpConfigurationTest {
    private val runner = WebApplicationContextRunner().withConfiguration(AutoConfigurations.of(CoordinationHttpConfiguration::class.java))
    private val mutualTls = arrayOf("server.ssl.bundle=coordination", "server.ssl.client-auth=need")
    private val enabled = arrayOf("framoryx.coordination.http.enabled=true", "framoryx.coordination.http.executors[0]=spiffe://framoryx.test/worker")

    @Test
    fun `http exposure stays disabled by default and without coordination use cases`() {
        runner.withUserConfiguration(UseCases::class.java).withPropertyValues(*mutualTls).run { context ->
            assertNull(context.startupFailure)
            assertFalse(context.containsBean("coordinationRoutes"))
        }
        runner.withPropertyValues(*mutualTls, *enabled).run { context ->
            assertNull(context.startupFailure)
            assertFalse(context.containsBean("coordinationRoutes"))
        }
    }

    @Test
    fun `explicit executors and mandatory client certificates expose the controller`() {
        runner.withUserConfiguration(UseCases::class.java).withPropertyValues(*mutualTls, *enabled).run { context ->
            assertNull(context.startupFailure)
            assertTrue(context.containsBean("coordinationRoutes"))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "server.ssl.client-auth=want", "server.ssl.enabled=false"])
    fun `startup fails when the server does not require client certificates`(override: String) {
        val properties = if (override.isEmpty()) enabled else arrayOf(*mutualTls, *enabled, override)
        runner.withUserConfiguration(UseCases::class.java).withPropertyValues(*properties).run { context ->
            val failure = assertNotNull(context.startupFailure)
            assertTrue(generateSequence(failure) { it.cause }.any { it is IllegalStateException })
        }
    }

    @Test
    fun `startup fails without an explicit executor allowlist`() {
        runner.withUserConfiguration(UseCases::class.java).withPropertyValues(*mutualTls, "framoryx.coordination.http.enabled=true").run { context ->
            assertNotNull(context.startupFailure)
        }
    }

    @Test
    fun `allowlist accepts only distinct absolute URIs`() {
        assertEquals(listOf("urn:framoryx:worker"), CoordinationHttpProperties(true, listOf("urn:framoryx:worker")).executors)
        assertTrue(CoordinationHttpProperties().executors.isEmpty())
        listOf(listOf("worker-1"), listOf("spiffe://a/b c"), listOf("urn:a", "urn:a"), listOf("spiffe://a/\u0007")).forEach {
            assertFailsWith<IllegalArgumentException> { CoordinationHttpProperties(true, it) }
        }
    }

    @Test
    fun `outcome routes require explicit opt-in on top of http exposure`() {
        assertFalse(CoordinationHttpProperties(true, listOf("urn:framoryx:worker")).outcomesEnabled)
        assertTrue(CoordinationHttpProperties(true, listOf("urn:framoryx:worker"), outcomesEnabled = true).outcomesEnabled)
        assertFailsWith<IllegalArgumentException> { CoordinationHttpProperties(outcomesEnabled = true) }
        runner.withUserConfiguration(UseCases::class.java)
            .withPropertyValues(*mutualTls, *enabled, "framoryx.coordination.http.outcomes-enabled=true").run { context ->
                assertNull(context.startupFailure)
                assertTrue(context.containsBean("coordinationRoutes"))
            }
    }

    @TestConfiguration(proxyBeanMethods = false)
    class UseCases {
        private val fixture = CoordinationExchangeFixture()

        @Bean
        fun acquireExtraction() = fixture.acquire

        @Bean
        fun lookupExtraction() = fixture.lookup

        @Bean
        fun renewExtraction() = fixture.renew

        @Bean
        fun completeExtraction() = fixture.complete

        @Bean
        fun failExtraction() = fixture.fail
    }
}
