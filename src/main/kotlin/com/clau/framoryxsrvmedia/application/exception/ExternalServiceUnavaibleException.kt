package com.clau.framoryxsrvmedia.application.exception

class ExternalServiceUnavaibleException(
    val status: Int = 500,
    serviceName: String? = null,
    message: String = "O serviço externo (${serviceName?.ifBlank { "*****" }}) está indisponível.",
    cause: Throwable? = null,
) : RuntimeException(message, cause)
