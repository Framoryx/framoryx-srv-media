package com.clau.framoryxsrvmedia.adapter.out.http

import com.clau.framoryxsrvmedia.adapter.observability.RequestContextHeaders
import org.springframework.http.HttpRequest
import org.springframework.http.client.ClientHttpRequestExecution
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.http.client.ClientHttpResponse

class InternalRequestContextInterceptor : ClientHttpRequestInterceptor {
    override fun intercept(
        request: HttpRequest,
        body: ByteArray,
        execution: ClientHttpRequestExecution,
    ): ClientHttpResponse {
        RequestContextHeaders.current().forEach { (header, value) -> request.headers.set(header, value) }
        return execution.execute(request, body)
    }
}
