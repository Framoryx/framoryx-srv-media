package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.domain.entity.ExecutionCompletion
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation

sealed interface TransitionOutcome : CoordinationOutcome {
    data class Renewed(val reservation: ExecutionReservation) : TransitionOutcome {
        override val kind = CoordinationOutcomeKind.RENEWED
    }
    data class Completed(val completion: ExecutionCompletion) : TransitionOutcome {
        override val kind = CoordinationOutcomeKind.COMPLETED
    }
    data class Failed(val failure: ExecutionFailure) : TransitionOutcome {
        override val kind = CoordinationOutcomeKind.FAILED
    }
    data class Rejected(val rejection: CoordinationRejection) : TransitionOutcome {
        override val kind = CoordinationOutcomeKind.REJECTED
    }
}
