package com.clau.framoryxsrvmedia.application.coordination

sealed interface RecoveryPolicy {
    data object Disabled : RecoveryPolicy

    data class Enabled(val maxAttempts: Int) : RecoveryPolicy {
        init {
            require(maxAttempts > 0) { "O máximo de tentativas deve ser positivo e incluir a primeira tentativa." }
        }

        fun allowsAnotherAttempt(existingAttempts: Int): Boolean = existingAttempts < maxAttempts
    }
}
