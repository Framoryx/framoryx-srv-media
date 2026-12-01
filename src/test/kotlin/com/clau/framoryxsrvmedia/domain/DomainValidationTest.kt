package com.clau.framoryxsrvmedia.domain

import com.clau.framoryxsrvmedia.domain.entity.ExtractionAttempt
import com.clau.framoryxsrvmedia.domain.entity.ZipArchive
import com.clau.framoryxsrvmedia.domain.enums.ExtractionMode
import com.clau.framoryxsrvmedia.domain.enums.ImageFormat
import com.clau.framoryxsrvmedia.domain.policy.RetentionPolicy
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionOptions
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionResult
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import com.clau.framoryxsrvmedia.domain.valueobject.VideoSegment
import com.clau.framoryxsrvmedia.domain.DomainFixtures as F
import com.clau.framoryxsrvmedia.domain.exception.DomainValidationException
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.time.Duration
import java.util.stream.Stream
import kotlin.test.assertFailsWith

class DomainValidationTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidModels")
    fun `invalid domain values are rejected`(name: String, create: () -> Any) {
        assertFailsWith<DomainValidationException>(name) { create() }
    }

    companion object {
        @JvmStatic
        fun invalidModels(): Stream<Arguments> {
            val cases: List<Pair<String, () -> Any>> = listOf(
                "bucket vazio" to { ObjectReference("", "key") },
                "chave em branco" to { ObjectReference("bucket", " ") },
                "id do vídeo vazio" to { F.video.copy(id = "") },
                "proprietário vazio" to { F.video.copy(ownerId = " ") },
                "id da extração vazio" to { F.job.copy(id = "") },
                "vídeo da extração vazio" to { F.job.copy(videoId = " ") },
                "solicitante vazio" to { F.job.copy(requestedBy = "") },
                "id da tentativa vazio" to { F.attempt.copy(id = " ") },
                "extração da tentativa vazia" to { F.attempt.copy(jobId = "") },
                "extração do resultado vazia" to { F.result.copy(jobId = "") },
                "vídeo do resultado vazio" to { F.result.copy(videoId = " ") },
                "tentativa do resultado vazia" to { F.result.copy(attemptId = "") },
                "nenhum frame" to { F.result.copy(frameCount = 0) },
                "frames negativos" to { F.result.copy(frameCount = -1) },
                "ZIP vazio" to { F.result.copy(archiveSizeBytes = 0) },
                "bytes negativos" to { F.result.copy(archiveSizeBytes = -1) },
                "duração negativa" to { F.result.copy(processingDuration = Duration.ofNanos(-1)) },
                "início negativo" to { VideoSegment(Duration.ofNanos(-1), Duration.ofSeconds(1)) },
                "trecho vazio" to { VideoSegment(Duration.ZERO, Duration.ZERO) },
                "fim antes do início" to { VideoSegment(Duration.ofSeconds(2), Duration.ofSeconds(1)) },
                "nenhum trecho" to { options(segments = emptyList()) },
                "amostragem zero" to { options(interval = Duration.ZERO) },
                "amostragem negativa" to { options(interval = Duration.ofNanos(-1)) },
                "todos os frames com intervalo positivo" to { options(mode = ExtractionMode.ALL_FRAMES) },
                "todos os frames com intervalo negativo" to {
                    options(mode = ExtractionMode.ALL_FRAMES, interval = Duration.ofNanos(-1))
                },
                "trechos sobrepostos" to {
                    options(segments = listOf(segment(0, 10), segment(9, 20)))
                },
                "trechos fora de ordem" to {
                    options(segments = listOf(segment(20, 30), segment(0, 10)))
                },
                "vídeo com retenção menor que 24h" to {
                    F.video.copy(retention = Duration.ofDays(1).minusNanos(1))
                },
                "vídeo com retenção maior que 30dias" to {
                    F.video.copy(retention = Duration.ofDays(30).plusNanos(1))
                },
                "ZIP com retenção menor que 24h" to {
                    archive(retention = Duration.ofDays(1).minusNanos(1))
                },
                "ZIP com retenção maior que 60dias" to {
                    archive(retention = Duration.ofDays(60).plusNanos(1))
                },
                "identificador do ZIP vazio" to { archive(id = " ") },
                "tentativa de outra extração" to { archive(attempt = F.attempt.copy(jobId = "other-job")) },
                "resultado de outra extração" to { archive(result = F.result.copy(jobId = "other-job")) },
                "resultado de outro vídeo" to { archive(result = F.result.copy(videoId = "other-video")) },
                "resultado de outra tentativa" to { archive(result = F.result.copy(attemptId = "other-attempt")) },
            )
            return cases.stream().map { (name, create) -> Arguments.of(name, create) }
        }

        private fun options(
            mode: ExtractionMode = ExtractionMode.SAMPLING,
            segments: List<VideoSegment> = F.options.segments,
            interval: Duration = Duration.ofSeconds(2),
        ) = ExtractionOptions(mode, segments, ImageFormat.PNG, interval)

        private fun segment(start: Long, end: Long) = VideoSegment(Duration.ofSeconds(start), Duration.ofSeconds(end))

        private fun archive(
            id: String = "zip-1",
            attempt: ExtractionAttempt = F.attempt,
            result: ExtractionResult = F.result,
            retention: Duration = RetentionPolicy.defaultArchive,
        ) = ZipArchive.create(id, F.job, attempt, result, F.now, retention)
    }
}
