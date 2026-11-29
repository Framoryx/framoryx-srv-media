package com.clau.framoryxsrvmedia.adapter.out.broker.message

data class ExtractionRequestedMessage(val jobId: String) {
    val schemaVersion: Int = 1
}
