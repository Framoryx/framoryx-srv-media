package com.clau.framoryxsrvmedia.adapter.`in`.coordination

import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.URI

@ConfigurationProperties("framoryx.coordination.http")
data class CoordinationHttpProperties(
    val enabled: Boolean = false,
    val executors: List<String> = emptyList(),
    val outcomesEnabled: Boolean = false,
) {
    init {
        require(!outcomesEnabled || enabled) { "As rotas de desfecho exigem a coordenação HTTP habilitada." }
        if (enabled) {
            require(executors.isNotEmpty()) { "Os executores autorizados devem ser configurados explicitamente." }
            require(executors.all(::isExecutorUri)) { "Cada executor autorizado deve ser uma URI absoluta sem espaços." }
            require(executors.toSet().size == executors.size) { "A lista de executores autorizados não pode ter repetições." }
        }
    }

    private fun isExecutorUri(value: String): Boolean =
        value.none { it.isWhitespace() || it.isISOControl() } &&
            runCatching { URI(value) }.getOrNull()?.let { it.isAbsolute && it.toString() == value } == true
}
