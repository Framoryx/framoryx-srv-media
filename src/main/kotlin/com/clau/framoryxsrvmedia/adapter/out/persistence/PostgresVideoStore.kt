package com.clau.framoryxsrvmedia.adapter.out.persistence

import com.clau.framoryxsrvmedia.application.port.out.VideoStore
import com.clau.framoryxsrvmedia.domain.entity.Video
import org.springframework.jdbc.core.simple.JdbcClient

class PostgresVideoStore(private val jdbc: JdbcClient, private val database: DatabaseExecutor) : VideoStore {
    override fun create(video: Video) {
        PostgresText.validate(video.id, video.ownerId, video.source.bucket, video.source.key, video.source.versionId)
        database.write("register-video") {
            jdbc.sql("""
                INSERT INTO media_videos
                (id, owner_id, source_bucket, source_key, source_version_id,
                 uploaded_at_seconds, uploaded_at_nanos, retention_seconds, retention_nanos)
                VALUES (:id, :owner, :bucket, :key, :version, :uploaded, :uploadedNanos, :retention, :retentionNanos)
            """.trimIndent()).params(mapOf(
                "id" to video.id, "owner" to video.ownerId, "bucket" to video.source.bucket,
                "key" to video.source.key, "version" to video.source.versionId,
                "uploaded" to video.uploadedAt.epochSecond, "uploadedNanos" to video.uploadedAt.nano,
                "retention" to video.retention.seconds, "retentionNanos" to video.retention.nano,
            )).update()
        }
    }

    override fun findById(id: String): Video? {
        PostgresText.validate(id)
        return database.execute("find-video") {
            jdbc.sql("SELECT * FROM media_videos WHERE id = :id").param("id", id)
                .query { row, _ -> MediaRowMapping.video(row) }.optional().orElse(null)
        }
    }
}
