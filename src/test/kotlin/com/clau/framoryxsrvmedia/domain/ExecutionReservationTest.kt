package com.clau.framoryxsrvmedia.domain

import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation
import com.clau.framoryxsrvmedia.domain.exception.DomainValidationException
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ExecutionReservationTest {
    private val source = DomainFixtures.source
    private val destination = ObjectReference("archives", "attempt-1.zip")
    private val expiresAt = DomainFixtures.now.plusSeconds(30)

    @Test
    fun `valid reservations preserve opaque acquisition and executor identities`() {
        val reservation = ExecutionReservation(
            DomainFixtures.attempt, " acquisition / 日本 😀 ", " executor / 日本 😀 ",
            source, destination, expiresAt,
        )

        assertEquals(" acquisition / 日本 😀 ", reservation.acquisitionKey)
        assertEquals(" executor / 日本 😀 ", reservation.executorId)
        assertEquals(DomainFixtures.attempt, reservation.attempt)
        assertEquals(source, reservation.source)
        assertEquals(destination, reservation.destination)
    }

    @Test
    fun `acquisition and executor identifiers cannot be blank`() {
        for (invalid in listOf("", " ", "\t\n", "\u2003")) {
            assertFailsWith<DomainValidationException> { reservation().copy(acquisitionKey = invalid) }
            assertFailsWith<DomainValidationException> { reservation().copy(executorId = invalid) }
        }
    }

    @Test
    fun `expiry must be strictly after creation`() {
        for (invalid in listOf(DomainFixtures.attempt.createdAt, DomainFixtures.attempt.createdAt.minusNanos(1))) {
            assertFailsWith<DomainValidationException> { reservation().copy(leaseExpiresAt = invalid) }
        }
    }

    @Test
    fun `source cannot be the destination even when a different version is supplied`() {
        for (version in listOf<String?>(null, "", "different-version", source.versionId)) {
            assertFailsWith<DomainValidationException> { reservation().copy(destination = source.copy(versionId = version)) }
        }
    }

    @Test
    fun `different bucket or key can identify a distinct destination`() {
        for (distinct in listOf(source.copy(bucket = "other-bucket"), source.copy(key = "other-key"))) {
            assertEquals(distinct, reservation().copy(destination = distinct).destination)
        }
    }

    @Test
    fun `the exact expiry boundary ends execution authorization`() {
        val reservation = reservation()
        val cases = listOf(
            expiresAt.minusNanos(1) to true,
            expiresAt to false,
            expiresAt.plusNanos(1) to false,
        )
        for ((observedAt, expected) in cases) assertEquals(expected, reservation.isActiveAt(observedAt))
    }

    @Test
    fun `the domain does not impose an undefined maximum lease duration`() {
        assertEquals(Instant.MAX, reservation().copy(leaseExpiresAt = Instant.MAX).leaseExpiresAt)
    }

    private fun reservation() = ExecutionReservation(
        DomainFixtures.attempt, "acquisition-1", "executor-1", source, destination, expiresAt,
    )
}
