package com.clau.framoryxsrvmedia.application.coordination

import java.time.Duration

internal fun validatedLeaseDuration(value: Duration): Duration {
    require(value > Duration.ZERO && value.nano % 1_000_000 == 0) {
        "A duração da reserva deve ser positiva e exata em milissegundos."
    }
    value.toMillis()
    return value
}
