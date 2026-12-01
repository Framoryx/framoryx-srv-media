package com.clau.framoryxsrvmedia.application.exception

class DomainException(
    val status: Int = 422,
    message: String = "A operação não atende às regras de negócio.",
    cause: Throwable? = null,
) : RuntimeException(message, cause)
