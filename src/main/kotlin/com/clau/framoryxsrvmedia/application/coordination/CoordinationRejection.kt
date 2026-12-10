package com.clau.framoryxsrvmedia.application.coordination

enum class CoordinationRejection(val code: String) {
    RESULT_CONFLICT("result_conflict"),
    FAILURE_CONFLICT("failure_conflict"),
    INVALID_RESULT("invalid_request"),
    JOB_NOT_FOUND("job_not_found"),
    ATTEMPT_UNAVAILABLE("attempt_unavailable"),
    ATTEMPT_OBSOLETE("attempt_obsolete"),
    ACQUISITION_OWNER_MISMATCH("forbidden"),
    JOB_NOT_ELIGIBLE("job_not_eligible"),
}
