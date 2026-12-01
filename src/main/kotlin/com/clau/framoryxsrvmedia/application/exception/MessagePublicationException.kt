package com.clau.framoryxsrvmedia.application.exception

class MessagePublicationException(
    val failure: PublicationFailure,
    message: String,
    cause: Throwable? = null,
) : IntegrationException(failure.name, message, cause)
