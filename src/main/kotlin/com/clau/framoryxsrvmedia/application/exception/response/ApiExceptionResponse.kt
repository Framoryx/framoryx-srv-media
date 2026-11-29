package com.clau.framoryxsrvmedia.application.exception.response

data class ApiExceptionResponse(
    val status: Int,
    val timestamp: Long,
    val message: String?,
    val path: String?,
    val subErrors: List<ApiSubErrorExceptionResponse> = emptyList(),
)
