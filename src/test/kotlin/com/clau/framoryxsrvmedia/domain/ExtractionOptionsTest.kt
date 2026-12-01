package com.clau.framoryxsrvmedia.domain

import com.clau.framoryxsrvmedia.domain.enums.ExtractionMode
import com.clau.framoryxsrvmedia.domain.enums.ImageFormat
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionOptions
import com.clau.framoryxsrvmedia.domain.valueobject.VideoSegment
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class ExtractionOptionsTest {
    @ParameterizedTest
    @EnumSource(ImageFormat::class)
    fun `both formats support sampling and all frames with adjacent segments`(format: ImageFormat) {
        val segments = listOf(
            VideoSegment(Duration.ZERO, Duration.ofSeconds(10)),
            VideoSegment(Duration.ofSeconds(10), Duration.ofSeconds(20)),
        )
        val sampled = ExtractionOptions(ExtractionMode.SAMPLING, segments, format, Duration.ofNanos(1))
        val all = ExtractionOptions(ExtractionMode.ALL_FRAMES, segments, format)
        assertEquals(Duration.ofNanos(1), sampled.frameInterval)
        assertEquals(Duration.ZERO, all.frameInterval)
        assertEquals(segments, all.segments)
    }

    @Test
    fun `options keep immutable independent ordered segments and value equality`() {
        val segments = DomainFixtures.options.segments.toMutableList()
        val options = ExtractionOptions(ExtractionMode.SAMPLING, segments, ImageFormat.PNG, Duration.ofSeconds(3))
        segments.clear()
        assertEquals(DomainFixtures.options.segments, options.segments)
        assertEquals(DomainFixtures.options, options)
        assertEquals(DomainFixtures.options.hashCode(), options.hashCode())
        assertNotEquals(options, ExtractionOptions(ExtractionMode.ALL_FRAMES, options.segments, ImageFormat.PNG))
        assertFailsWith<UnsupportedOperationException> { (options.segments as MutableList).clear() }
    }

    @Test
    fun `large intervals and exact nanosecond measurements are not truncated or capped`() {
        val duration = Duration.ofNanos(9007199254740993L)
        val options = ExtractionOptions(
            ExtractionMode.SAMPLING, listOf(VideoSegment(Duration.ZERO, duration)), ImageFormat.JPEG,
            duration.plusDays(1),
        )
        assertEquals(9007199254740993L, options.segments.single().end.toNanos())
        assertEquals(duration.plusDays(1), options.frameInterval)
        assertEquals(duration, DomainFixtures.result.processingDuration)
        assertEquals(Duration.ZERO, DomainFixtures.result.copy(processingDuration = Duration.ZERO).processingDuration)
        assertEquals(Long.MAX_VALUE, DomainFixtures.result.copy(frameCount = Long.MAX_VALUE).frameCount)
    }
}
