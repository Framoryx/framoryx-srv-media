package com.clau.framoryxsrvmedia.domain.valueobject

import com.clau.framoryxsrvmedia.domain.validation.requireDomain
import java.time.Duration

data class VideoSegment(
    val start: Duration,
    val end: Duration,
) {
    init {
        requireDomain(!start.isNegative, "O início do trecho não pode ser negativo.")
        requireDomain(end > start, "O fim do trecho deve ser posterior ao início.")
    }
}
