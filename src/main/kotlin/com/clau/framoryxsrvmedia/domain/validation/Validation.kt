package com.clau.framoryxsrvmedia.domain.validation

import com.clau.framoryxsrvmedia.domain.exception.DomainValidationException

internal fun requireDomain(condition: Boolean, message: String) {
    if (!condition) throw DomainValidationException(message)
}

internal fun validateIdentifier(value: String, name: String) {
    requireDomain(value.isNotBlank(), "$name deve ser informado.")
}
