package com.clau.framoryxsrvmedia.adapter.`in`.context

import org.slf4j.MDC

class RequestContextScope(context: RequestContext?) : AutoCloseable {
    private val previous = RequestContext.mdcKeys.associateWith(MDC::get)
    private var closed = false

    init {
        setValues(context?.mdcValues().orEmpty())
    }

    override fun close() {
        if (closed) return
        closed = true
        setValues(previous)
    }

    private fun setValues(values: Map<String, String?>) {
        RequestContext.mdcKeys.forEach { key ->
            val value = values[key]
            if (value == null) MDC.remove(key) else MDC.put(key, value)
        }
    }
}
