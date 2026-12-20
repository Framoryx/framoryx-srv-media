package com.clau.framoryxsrvmedia.adapter.`in`.coordination

import com.clau.framoryxsrvmedia.application.coordination.RecoveryPolicy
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
    val recovery: Recovery = Recovery(),
) {
    data class Recovery(val enabled: Boolean = false, val maxAttempts: Int? = null) {
        init {
            if (enabled) {
                require(requireNotNull(maxAttempts) { "O máximo de tentativas deve ser configurado explicitamente." } > 0) {
                    "O máximo de tentativas deve ser positivo e incluir a primeira tentativa."
                }
            }
        }

        fun policy(): RecoveryPolicy = if (enabled) RecoveryPolicy.Enabled(requireNotNull(maxAttempts)) else RecoveryPolicy.Disabled
    }

    init {
        if (enabled) {
            validatedLeaseDuration(requireNotNull(leaseDuration) { "A duração da reserva deve ser configurada explicitamente." })
            validateIdentifier(requireNotNull(archiveBucket) { "O bucket de arquivos deve ser configurado explicitamente." }, "O bucket de arquivos")
        }
    }
}
