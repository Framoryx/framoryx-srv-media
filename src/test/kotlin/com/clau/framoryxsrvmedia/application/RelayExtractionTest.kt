package com.clau.framoryxsrvmedia.application

import com.clau.framoryxsrvmedia.application.exception.MessagePublicationException
import com.clau.framoryxsrvmedia.application.exception.PublicationFailure
import com.clau.framoryxsrvmedia.application.message.DispatchContext
import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch
import com.clau.framoryxsrvmedia.application.message.OutboxClaim
import com.clau.framoryxsrvmedia.application.message.RelayOutcome
import com.clau.framoryxsrvmedia.application.port.out.ExtractionDispatcher
import com.clau.framoryxsrvmedia.application.port.out.ExtractionOutbox
import com.clau.framoryxsrvmedia.application.port.out.OutboxAttemptScope
import com.clau.framoryxsrvmedia.application.usecase.RelayExtraction
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Duration
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class RelayExtractionTest {
    private val claim = OutboxClaim(ExtractionDispatch("stable-message", "job-1"), DispatchContext("correlation", "journal", "session"), UUID.randomUUID())
    private val lease = Duration.ofSeconds(30)
    private val delay = Duration.ofSeconds(5)

    @Test
    fun `empty outbox does not enter scope or publish`() {
        val fixture = Fixture(available = null)
        assertEquals(RelayOutcome.EMPTY, fixture.relay.relayOne())
        assertEquals(listOf("claim"), fixture.calls)
    }

    @Test
    fun `confirmed publication is marked only after dispatcher succeeds within scope`() {
        val fixture = Fixture()
        assertEquals(RelayOutcome.PUBLISHED, fixture.relay.relayOne())
        assertEquals(listOf("claim", "scope", "dispatch", "published", "scope.closed"), fixture.calls)
    }

    @ParameterizedTest
    @EnumSource(PublicationFailure::class)
    fun `classified failure schedules same intent without publishing again`(failure: PublicationFailure) {
        val fixture = Fixture(publicationFailure = MessagePublicationException(failure, "Falha controlada"))
        assertEquals(RelayOutcome.RETRY_SCHEDULED, fixture.relay.relayOne())
        assertEquals(listOf("claim", "scope", "dispatch", "retry", "scope.closed"), fixture.calls)
        assertEquals(failure, fixture.retryFailure)
        assertSame(claim, fixture.retriedClaim)
    }

    @Test
    fun `expired or replaced claim cannot be marked after confirmed publication`() {
        val fixture = Fixture(marked = false)
        assertEquals(RelayOutcome.CLAIM_LOST, fixture.relay.relayOne())
        assertEquals(listOf("claim", "scope", "dispatch", "published", "scope.closed"), fixture.calls)
    }

    @Test
    fun `expired claim cannot schedule another owners retry`() {
        val fixture = Fixture(publicationFailure = MessagePublicationException(PublicationFailure.UNKNOWN, "Resultado incerto"), marked = false)
        assertEquals(RelayOutcome.CLAIM_LOST, fixture.relay.relayOne())
        assertEquals(listOf("claim", "scope", "dispatch", "retry", "scope.closed"), fixture.calls)
    }

    @Test
    fun `unexpected publisher error preserves uncertainty without marking or rescheduling`() {
        val failure = IllegalStateException("Falha inesperada")
        val fixture = Fixture(publicationFailure = failure)
        assertSame(failure, assertFailsWith<IllegalStateException> { fixture.relay.relayOne() })
        assertEquals(listOf("claim", "scope", "dispatch", "scope.closed"), fixture.calls)
    }

    @Test
    fun `uncertain commit after publish is not converted into a publication retry`() {
        val failure = IllegalStateException("Commit incerto")
        val fixture = Fixture(databaseFailure = failure)
        assertSame(failure, assertFailsWith<IllegalStateException> { fixture.relay.relayOne() })
        assertEquals(listOf("claim", "scope", "dispatch", "published", "scope.closed"), fixture.calls)
    }

    @Test
    fun `retry persistence failure is propagated for later reconciliation`() {
        val failure = IllegalStateException("Commit incerto")
        val fixture = Fixture(publicationFailure = MessagePublicationException(PublicationFailure.UNKNOWN, "Resultado incerto"), databaseFailure = failure)
        assertSame(failure, assertFailsWith<IllegalStateException> { fixture.relay.relayOne() })
        assertEquals(listOf("claim", "scope", "dispatch", "retry", "scope.closed"), fixture.calls)
    }

    @Test
    fun `invalid or inexact operational durations are rejected`() {
        for (invalid in listOf(Duration.ZERO, Duration.ofMillis(-1), Duration.ofNanos(1), Duration.ofNanos(1_000_001))) {
            assertFailsWith<IllegalArgumentException> { Fixture().build(invalid, delay) }
            assertFailsWith<IllegalArgumentException> { Fixture().build(lease, invalid) }
        }
        assertFailsWith<ArithmeticException> { Fixture().build(Duration.ofSeconds(Long.MAX_VALUE), delay) }
    }

    private inner class Fixture(
        private val available: OutboxClaim? = claim,
        private val publicationFailure: RuntimeException? = null,
        private val databaseFailure: RuntimeException? = null,
        private val marked: Boolean = true,
    ) {
        val calls = mutableListOf<String>()
        var retryFailure: PublicationFailure? = null
        var retriedClaim: OutboxClaim? = null
        private var inScope = false
        private val outbox = object : ExtractionOutbox {
            override fun claim(lease: Duration): OutboxClaim? {
                assertEquals(this@RelayExtractionTest.lease, lease)
                calls += "claim"
                return available
            }
            override fun published(claim: OutboxClaim): Boolean {
                assertEquals(true, inScope)
                assertSame(this@RelayExtractionTest.claim, claim)
                calls += "published"
                if (databaseFailure != null) throw databaseFailure
                return marked
            }
            override fun retry(claim: OutboxClaim, failure: PublicationFailure, delay: Duration): Boolean {
                assertEquals(true, inScope)
                assertSame(this@RelayExtractionTest.claim, claim)
                assertEquals(this@RelayExtractionTest.delay, delay)
                calls += "retry"
                retriedClaim = claim
                retryFailure = failure
                if (databaseFailure != null) throw databaseFailure
                return marked
            }
        }
        private val dispatcher = ExtractionDispatcher { dispatch ->
            assertEquals(true, inScope)
            assertSame(claim.dispatch, dispatch)
            calls += "dispatch"
            if (publicationFailure != null) throw publicationFailure
        }
        private val scope = OutboxAttemptScope { scopedClaim, action ->
            assertSame(claim, scopedClaim)
            calls += "scope"
            inScope = true
            try { action() } finally {
                inScope = false
                calls += "scope.closed"
            }
        }
        val relay = build(lease, delay)
        fun build(lease: Duration, delay: Duration) = RelayExtraction(outbox, dispatcher, scope, lease, delay)
    }
}
