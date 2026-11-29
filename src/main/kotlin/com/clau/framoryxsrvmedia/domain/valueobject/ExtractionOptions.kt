package com.clau.framoryxsrvmedia.domain.valueobject

import com.clau.framoryxsrvmedia.domain.enums.ExtractionMode
import com.clau.framoryxsrvmedia.domain.enums.ImageFormat
import com.clau.framoryxsrvmedia.domain.validation.requireDomain
import java.time.Duration

class ExtractionOptions(
    val mode: ExtractionMode,
    segments: List<VideoSegment>,
    val imageFormat: ImageFormat,
    val frameInterval: Duration = Duration.ZERO,
) {
    val segments: List<VideoSegment> = java.util.List.copyOf(segments)

    init {
        requireDomain(this.segments.isNotEmpty(), "Ao menos um trecho deve ser informado.")
        when (mode) {
            ExtractionMode.SAMPLING -> requireDomain(
                frameInterval > Duration.ZERO,
                "A amostragem exige intervalo positivo explícito.",
            )

            ExtractionMode.ALL_FRAMES -> requireDomain(
                frameInterval == Duration.ZERO,
                "O modo de todos os frames não permite intervalo de amostragem.",
            )
        }
        requireDomain(
            this.segments.zipWithNext().all { (previous, next) -> next.start >= previous.end },
            "Os trechos devem estar em ordem cronológica e sem sobreposição.",
        )
    }

    override fun equals(other: Any?): Boolean = other is ExtractionOptions &&
        mode == other.mode && segments == other.segments &&
        imageFormat == other.imageFormat && frameInterval == other.frameInterval

    override fun hashCode(): Int = listOf(mode, segments, imageFormat, frameInterval).hashCode()
}
