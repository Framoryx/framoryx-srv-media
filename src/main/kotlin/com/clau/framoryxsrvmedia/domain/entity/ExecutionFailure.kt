package com.clau.framoryxsrvmedia.domain.entity

import com.clau.framoryxsrvmedia.domain.valueobject.FailureReport
import java.time.Instant

data class ExecutionFailure(val report: FailureReport, val recordedAt: Instant)
