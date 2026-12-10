package com.clau.framoryxsrvmedia.domain.entity

import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionResult
import java.time.Instant

data class ExecutionCompletion(val result: ExtractionResult, val completedAt: Instant)
