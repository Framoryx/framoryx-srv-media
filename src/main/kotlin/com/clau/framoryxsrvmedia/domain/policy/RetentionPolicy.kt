package com.clau.framoryxsrvmedia.domain.policy

import com.clau.framoryxsrvmedia.domain.validation.requireDomain
import java.time.Duration

object RetentionPolicy {
    val minimum: Duration = Duration.ofDays(1)
    val defaultVideo: Duration = Duration.ofDays(7)
    val maximumVideo: Duration = Duration.ofDays(30)
    val defaultArchive: Duration = Duration.ofDays(15)
    val maximumArchive: Duration = Duration.ofDays(60)

    internal fun validateVideo(retention: Duration) {
        requireDomain(retention in minimum..maximumVideo, "A retenção do vídeo deve ser de 24 horas a 30 dias.")
    }

    internal fun validateArchive(retention: Duration) {
        requireDomain(retention in minimum..maximumArchive, "A retenção do ZIP deve ser de 24 horas a 60 dias.")
    }
}
