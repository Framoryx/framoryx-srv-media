package com.clau.framoryxsrvmedia.adapter.observability

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import org.springframework.context.annotation.Configuration
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

@Configuration(proxyBeanMethods = false)
class RequestCompletionLogging : WebMvcConfigurer, HandlerInterceptor {
    private val log = LoggerFactory.getLogger(RequestCompletionLogging::class.java)
    private val startedKey = "${javaClass.name}.started"
    private val completedKey = "${javaClass.name}.completed"

    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(this).excludePathPatterns("/actuator", "/actuator/**")
    }

    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        if (request.getAttribute(startedKey) == null) request.setAttribute(startedKey, System.nanoTime())
        return true
    }

    override fun afterCompletion(request: HttpServletRequest, response: HttpServletResponse, handler: Any, ex: Exception?) {
        if (request.getAttribute(completedKey) == true) return
        request.setAttribute(completedKey, true)
        val started = request.getAttribute(startedKey) as? Long ?: return
        val failed = ex != null || response.status >= 400
        val level = when {
            ex != null || response.status >= 500 -> Level.ERROR
            failed -> Level.WARN
            else -> Level.INFO
        }
        log.atLevel(level)
            .addKeyValue("event", "http.request.completed")
            .addKeyValue("event.outcome", if (failed) "failure" else "success")
            .addKeyValue("http.request.method", request.method)
            .addKeyValue("url.path", request.requestURI)
            .addKeyValue("http.status_code", response.status)
            .addKeyValue("duration_ms", (System.nanoTime() - started).coerceAtLeast(0) / 1_000_000)
            .log("Requisição HTTP concluída.")
    }
}
