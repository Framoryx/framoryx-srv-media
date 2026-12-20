package com.clau.framoryxsrvmedia.adapter.`in`.coordination

import com.clau.framoryxsrvmedia.application.usecase.AcquireExtraction
import com.clau.framoryxsrvmedia.application.usecase.CompleteExtraction
import com.clau.framoryxsrvmedia.application.usecase.FailExtraction
import com.clau.framoryxsrvmedia.application.usecase.LookupExtraction
import com.clau.framoryxsrvmedia.application.usecase.RenewExtraction
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.core.env.Environment
import org.springframework.web.servlet.function.RouterFunction
import org.springframework.web.servlet.function.ServerResponse

@AutoConfiguration(after = [ExecutionCoordinationConfiguration::class])
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(AcquireExtraction::class, LookupExtraction::class, RenewExtraction::class, CompleteExtraction::class, FailExtraction::class)
@ConditionalOnProperty(prefix = "framoryx.coordination.http", name = ["enabled"], havingValue = "true")
@EnableConfigurationProperties(CoordinationHttpProperties::class)
class CoordinationHttpConfiguration {
    @Bean
    fun coordinationRoutes(
        acquire: AcquireExtraction,
        lookup: LookupExtraction,
        renew: RenewExtraction,
        complete: CompleteExtraction,
        fail: FailExtraction,
        properties: CoordinationHttpProperties,
        environment: Environment,
    ): RouterFunction<ServerResponse> {
        requireMutualTls(environment)
        val exchange = CoordinationExchange(acquire, lookup, renew, complete, fail)
        return CoordinationRoutes(exchange, CoordinationIdentity(properties.executors), properties.outcomesEnabled).routes()
    }

    private fun requireMutualTls(environment: Environment) {
        val tlsEnabled = environment.getProperty("server.ssl.enabled", Boolean::class.java, true)
        val identityConfigured = listOf("server.ssl.bundle", "server.ssl.key-store", "server.ssl.certificate")
            .any { !environment.getProperty(it).isNullOrBlank() }
        val clientCertificateRequired = environment.getProperty("server.ssl.client-auth").equals("need", ignoreCase = true)
        check(tlsEnabled && identityConfigured && clientCertificateRequired) {
            "A coordenação HTTP exige TLS no servidor com certificado de cliente obrigatório (server.ssl.client-auth=need)."
        }
    }
}
