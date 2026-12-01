package com.clau.framoryxsrvmedia.domain

import com.clau.framoryxsrvmedia.domain.entity.ExtractionAttempt
import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob
import com.clau.framoryxsrvmedia.domain.entity.Video
import com.clau.framoryxsrvmedia.domain.enums.ExtractionMode
import com.clau.framoryxsrvmedia.domain.enums.ImageFormat
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionOptions
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionResult
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import com.clau.framoryxsrvmedia.domain.valueobject.VideoSegment
import java.time.Duration
import java.time.Instant

internal object DomainFixtures {
    val now: Instant = Instant.parse("2026-11-29T12:00:00Z")
    val source = ObjectReference("originals", "videos/original.mp4", "version-1")
    val options = ExtractionOptions(
        mode = ExtractionMode.SAMPLING,
        segments = listOf(VideoSegment(Duration.ZERO, Duration.ofSeconds(30))),
        imageFormat = ImageFormat.PNG,
        frameInterval = Duration.ofSeconds(3),
    )
    val video = Video("video-1", "video-owner", source, now)
    val job = ExtractionJob("job-1", video.id, "requester", options, now)
    val attempt = ExtractionAttempt("attempt-1", job.id, now)
    val result = ExtractionResult(
        job.id, video.id, attempt.id, ObjectReference("archives", "jobs/job-1/attempt-1.zip"),
        frameCount = 10, archiveSizeBytes = 512, processingDuration = Duration.ofNanos(9007199254740993L),
    )
}
