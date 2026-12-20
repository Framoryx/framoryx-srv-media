package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.domain.entity.ExecutionCompletion
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import java.time.Instant

sealed interface LookupOutcome : CoordinationOutcome {
    data class Completed(val completion: ExecutionCompletion) : LookupOutcome {
        override val kind = CoordinationOutcomeKind.COMPLETED
    }

    data class Failed(val failure: ExecutionFailure) : LookupOutcome {
        override val kind = CoordinationOutcomeKind.FAILED
    }

    data object NotFound : LookupOutcome {
        override val kind = CoordinationOutcomeKind.NOT_FOUND
    }

    data object Unassigned : LookupOutcome {
        override val kind = CoordinationOutcomeKind.UNASSIGNED
    }

    data class Active(val attemptId: String, val leaseExpiresAt: Instant) : LookupOutcome {
        override val kind = CoordinationOutcomeKind.ACTIVE
    }
}
