package com.clau.framoryxsrvmedia.domain

import com.clau.framoryxsrvmedia.domain.entity.Video
import com.clau.framoryxsrvmedia.domain.entity.ZipArchive
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import com.clau.framoryxsrvmedia.domain.DomainFixtures as F
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class MediaEntitiesTest {
    @Test
    fun `identities and object locations remain opaque and optional versions are preserved`() {
        val source = ObjectReference(" bucket ", " path with spaces.mp4 ")
        val video = Video(" opaque id ", "owner", source, F.now)
        assertEquals(" opaque id ", video.id)
        assertEquals(" bucket ", video.source.bucket)
        assertEquals(" path with spaces.mp4 ", video.source.key)
        assertNull(source.versionId)
        assertEquals("", source.copy(versionId = "").versionId)
        assertEquals("version-1", F.video.source.versionId)
    }

    @Test
    fun `default retention begins at accepted upload and archive availability independently`() {
        val availableAt = F.now.plus(Duration.ofDays(6))
        val zip = ZipArchive.create("zip-1", F.job, F.attempt, F.result, availableAt)
        assertEquals(F.now.plus(Duration.ofDays(7)), F.video.expiresAt)
        assertEquals(availableAt.plus(Duration.ofDays(15)), zip.expiresAt)
        assertEquals(F.job.requestedBy, zip.ownerId)
        assertNotEquals(F.video.ownerId, zip.ownerId)
        assertEquals(F.job.id, zip.jobId)
        assertEquals(F.video.id, zip.videoId)
        assertEquals(F.attempt.id, zip.attemptId)
        assertEquals(F.result, zip.result)
    }

    @ParameterizedTest
    @ValueSource(longs = [1, 30])
    fun `video retention accepts both confirmed boundaries`(days: Long) {
        assertEquals(F.now.plus(Duration.ofDays(days)), F.video.copy(retention = Duration.ofDays(days)).expiresAt)
    }

    @ParameterizedTest
    @ValueSource(longs = [1, 60])
    fun `archive retention accepts both confirmed boundaries`(days: Long) {
        val zip = ZipArchive.create("zip-1", F.job, F.attempt, F.result, F.now, Duration.ofDays(days))
        assertEquals(F.now.plus(Duration.ofDays(days)), zip.expiresAt)
    }

    @Test
    fun `one video supports distinct jobs and archives without changing original retention`() {
        val originalExpiration = F.video.expiresAt
        val first = ZipArchive.create("zip-1", F.job, F.attempt, F.result, F.now)
        val secondJob = F.job.copy(id = "job-2", requestedBy = "other-requester")
        val secondAttempt = F.attempt.copy(id = "attempt-2", jobId = secondJob.id)
        val secondResult = F.result.copy(jobId = secondJob.id, attemptId = secondAttempt.id)
        val second = ZipArchive.create("zip-2", secondJob, secondAttempt, secondResult, F.now.plusSeconds(1))
        assertEquals(first.videoId, second.videoId)
        assertNotEquals(first.jobId, second.jobId)
        assertNotEquals(first.ownerId, second.ownerId)
        assertEquals(originalExpiration, F.video.expiresAt)
    }
}
