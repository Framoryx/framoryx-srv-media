package com.clau.framoryxsrvmedia.adapter.out.http

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.client.RestClient

@Configuration(proxyBeanMethods = false)
class InternalHttpClientConfiguration {
    @Bean
    fun internalRestClient(builder: RestClient.Builder): RestClient = builder.clone()
        .requestInterceptor(InternalRequestContextInterceptor())
        .build()
}
