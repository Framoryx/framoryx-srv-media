package com.clau.framoryxsrvmedia.adapter.out.persistence

import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob
import com.clau.framoryxsrvmedia.domain.entity.Video
import com.clau.framoryxsrvmedia.domain.enums.ExtractionMode
import com.clau.framoryxsrvmedia.domain.enums.ImageFormat
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionOptions
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import com.clau.framoryxsrvmedia.domain.valueobject.VideoSegment
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant

object MediaRowMapping {
    fun video(row: ResultSet) = Video(
        id = row.getString("id"),
        ownerId = row.getString("owner_id"),
        source = ObjectReference(row.getString("source_bucket"), row.getString("source_key"), row.getString("source_version_id")),
        uploadedAt = instant(row, "uploaded_at"),
        retention = duration(row, "retention"),
    )

    fun job(row: ResultSet, segments: List<VideoSegment>) = ExtractionJob(
        id = row.getString("id"),
        videoId = row.getString("video_id"),
        requestedBy = row.getString("requested_by"),
        requestedAt = instant(row, "requested_at"),
        options = ExtractionOptions(
            mode = when (row.getString("mode")) {
                "sampling" -> ExtractionMode.SAMPLING
                "all_frames" -> ExtractionMode.ALL_FRAMES
                else -> error("Modo de extração persistido desconhecido.")
            },
            segments = segments,
            imageFormat = when (row.getString("image_format")) {
                "png" -> ImageFormat.PNG
                "jpeg" -> ImageFormat.JPEG
                else -> error("Formato de imagem persistido desconhecido.")
            },
            frameInterval = duration(row, "frame_interval"),
        ),
    )

    fun segment(row: ResultSet) = VideoSegment(duration(row, "start"), duration(row, "end"))

    private fun instant(row: ResultSet, prefix: String) = Instant.ofEpochSecond(row.getLong("${prefix}_seconds"), row.getInt("${prefix}_nanos").toLong())

    private fun duration(row: ResultSet, prefix: String) = Duration.ofSeconds(row.getLong("${prefix}_seconds"), row.getInt("${prefix}_nanos").toLong())
}
