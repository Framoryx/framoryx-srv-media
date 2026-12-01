package com.clau.framoryxsrvmedia.adapter.`in`.filter

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.stereotype.Component
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContext
import com.clau.framoryxsrvmedia.adapter.`in`.context.RequestContextScope
import com.clau.framoryxsrvmedia.adapter.observability.RequestContextSpanAttributes
import io.opentelemetry.api.trace.Span
import java.util.UUID

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
class ContextRequestFilter : OncePerRequestFilter() {

    companion object {
        const val CORRELATION_ID_HEADER_NAME = "X-Correlation-ID"
        const val JOURNAL_ID_HEADER_NAME = "X-Journal-ID"
        const val SESSION_ID_HEADER_NAME = "X-Session-ID"

        private val CONTEXT_ATTRIBUTE = ContextRequestFilter::class.java.name + ".context"
    }

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain
    ) {

        val context = request.getAttribute(CONTEXT_ATTRIBUTE) as? RequestContext
            ?: createContext(request).also { request.setAttribute(CONTEXT_ATTRIBUTE, it) }

        response.setHeader(CORRELATION_ID_HEADER_NAME, context.correlationId)
        response.setHeader(JOURNAL_ID_HEADER_NAME, context.journalId)
        response.setHeader(SESSION_ID_HEADER_NAME, context.sessionId)
        response.setHeader("X-Request-ID", context.requestId)
        RequestContextScope(context).use {
            RequestContextSpanAttributes.enrich(Span.current(), context)
            filterChain.doFilter(request, response)
        }
    }

    override fun shouldNotFilterAsyncDispatch() = false

    override fun shouldNotFilterErrorDispatch() = false

    override fun doFilterNestedErrorDispatch(request: HttpServletRequest, response: HttpServletResponse, filterChain: FilterChain) {
        doFilterInternal(request, response, filterChain)
    }

    private fun createContext(request: HttpServletRequest) = RequestContext(
        requestId = UUID.randomUUID().toString(),
        correlationId = headerOrNewId(request, CORRELATION_ID_HEADER_NAME),
        sessionId = headerOrNewId(request, SESSION_ID_HEADER_NAME),
        journalId = headerOrNewId(request, JOURNAL_ID_HEADER_NAME),
    )

    private fun headerOrNewId(request: HttpServletRequest, name: String): String {
        val values = request.getHeaders(name).toList()
        return values.singleOrNull()
            ?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }
            ?: UUID.randomUUID().toString()
    }
}
