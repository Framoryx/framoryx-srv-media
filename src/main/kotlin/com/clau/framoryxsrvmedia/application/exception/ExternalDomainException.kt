package com.clau.framoryxsrvmedia.application.exception

class ExternalDomainException(
    val status: Int = 422,
    serviceName: String? = null,
    message: String = "O serviço externo (${serviceName?.ifBlank { "****" }}) retornou uma resposta inválida.",
    cause: Throwable? = null,
) : RuntimeException(message, cause)
