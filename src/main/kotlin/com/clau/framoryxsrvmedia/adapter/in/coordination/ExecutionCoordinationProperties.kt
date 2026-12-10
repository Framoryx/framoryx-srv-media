package com.clau.framoryxsrvmedia.adapter.`in`.coordination

import com.clau.framoryxsrvmedia.application.coordination.validatedLeaseDuration
import com.clau.framoryxsrvmedia.domain.validation.validateIdentifier
import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

@ConfigurationProperties("framoryx.coordination")
data class ExecutionCoordinationProperties(
    val enabled: Boolean = false,
    val leaseDuration: Duration? = null,
    val archiveBucket: String? = null,
    val archiveKeyPrefix: String = "",
) {
    init {
        if (enabled) {
            validatedLeaseDuration(requireNotNull(leaseDuration) { "A duração da reserva deve ser configurada explicitamente." })
            validateIdentifier(requireNotNull(archiveBucket) { "O bucket de arquivos deve ser configurado explicitamente." }, "O bucket de arquivos")
        }
    }
}
