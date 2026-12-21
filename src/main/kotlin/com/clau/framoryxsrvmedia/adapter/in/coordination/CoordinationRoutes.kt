package com.clau.framoryxsrvmedia.adapter.`in`.coordination

import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.MediaType
import org.springframework.web.servlet.function.RouterFunction
import org.springframework.web.servlet.function.RouterFunctions
import org.springframework.web.servlet.function.ServerRequest
import org.springframework.web.servlet.function.ServerResponse

internal class CoordinationRoutes(
    private val exchange: CoordinationExchange,
    private val identity: CoordinationIdentity,
    private val outcomesEnabled: Boolean = false,
) {
    fun routes(): RouterFunction<ServerResponse> {
        val builder = RouterFunctions.route()
            .POST("$BASE_PATH/acquire") { handle(CoordinationOperation.ACQUIRE, it) }
            .POST("$BASE_PATH/lookup") { handle(CoordinationOperation.LOOKUP, it) }
            .POST("$BASE_PATH/renew") { handle(CoordinationOperation.RENEW, it) }
        if (outcomesEnabled) {
            builder.POST("$BASE_PATH/complete") { handle(CoordinationOperation.COMPLETE, it) }
                .POST("$BASE_PATH/fail") { handle(CoordinationOperation.FAIL, it) }
        }
        return builder.build()
    }

    private fun handle(operation: CoordinationOperation, request: ServerRequest): ServerResponse {
        val servletRequest = request.servletRequest()
        val response = when (val caller = identity.resolve(servletRequest)) {
            CoordinationCaller.Unauthenticated -> CoordinationProblem.UNAUTHENTICATED.response()
            CoordinationCaller.Forbidden -> CoordinationProblem.FORBIDDEN.response()
            is CoordinationCaller.Executor -> body(servletRequest)
                ?.let { exchange.execute(operation, caller.id, it) }
                ?: CoordinationProblem.INVALID_REQUEST.response()
        }
        return ServerResponse.status(response.statusCode).headers { it.addAll(response.headers) }.body(requireNotNull(response.body))
    }

    private fun body(request: HttpServletRequest): ByteArray? {
        val contentType = request.contentType?.let { runCatching { MediaType.parseMediaType(it) }.getOrNull() }
        if (contentType == null || !contentType.equalsTypeAndSubtype(MediaType.APPLICATION_JSON)) return null
        return request.inputStream.readNBytes(MAX_BODY_BYTES + 1).takeIf { it.size <= MAX_BODY_BYTES }
    }

    private companion object {
        const val BASE_PATH = "/internal/v1/extraction-coordination"
        const val MAX_BODY_BYTES = 64 * 1024
    }
}
