package com.clau.framoryxsrvmedia.application.exception

open class IntegrationException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
