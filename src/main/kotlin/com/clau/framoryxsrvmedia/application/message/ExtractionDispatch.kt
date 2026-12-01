package com.clau.framoryxsrvmedia.application.message

data class ExtractionDispatch(
    val messageId: String,
    val jobId: String,
) {
    init {
        require(messageId.isNotBlank()) { "O identificador da mensagem deve ser informado." }
        require(jobId.isNotBlank()) { "O identificador da extração deve ser informado." }
    }
}
