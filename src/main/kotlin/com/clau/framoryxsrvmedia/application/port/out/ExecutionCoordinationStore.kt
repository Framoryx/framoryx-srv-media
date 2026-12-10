package com.clau.framoryxsrvmedia.application.port.out

import com.clau.framoryxsrvmedia.application.coordination.ExecutionSnapshot

interface ExecutionCoordinationStore {
    fun <T : Any> withJob(jobId: String, action: (LockedExtraction) -> T): T?
    fun snapshot(jobId: String): ExecutionSnapshot?
}
