package com.clau.framoryxsrvmedia.application.coordination

import com.clau.framoryxsrvmedia.domain.entity.ExecutionCompletion
import com.clau.framoryxsrvmedia.domain.entity.ExecutionFailure
import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob
import com.clau.framoryxsrvmedia.domain.entity.ExecutionReservation

sealed interface AcquisitionOutcome : CoordinationOutcome {
    data class Completed(val completion: ExecutionCompletion) : AcquisitionOutcome {
        override val kind = CoordinationOutcomeKind.COMPLETED
    }

    data class Failed(val failure: ExecutionFailure) : AcquisitionOutcome {
        override val kind = CoordinationOutcomeKind.FAILED
    }

    data class Assigned(val job: ExtractionJob, val reservation: ExecutionReservation) : AcquisitionOutcome {
        override val kind = CoordinationOutcomeKind.ASSIGNED
    }

    data class Rejected(val rejection: CoordinationRejection) : AcquisitionOutcome {
        override val kind = CoordinationOutcomeKind.REJECTED
    }
}
