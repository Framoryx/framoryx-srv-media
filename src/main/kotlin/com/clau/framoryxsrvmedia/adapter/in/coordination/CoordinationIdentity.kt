package com.clau.framoryxsrvmedia.adapter.`in`.coordination

import jakarta.servlet.http.HttpServletRequest
import java.security.cert.X509Certificate

internal sealed interface CoordinationCaller {
    data class Executor(val id: String) : CoordinationCaller
    data object Unauthenticated : CoordinationCaller
    data object Forbidden : CoordinationCaller
}

internal class CoordinationIdentity(executors: Collection<String>) {
    private val authorized = executors.toSet()

    fun resolve(request: HttpServletRequest): CoordinationCaller {
        val chain = request.getAttribute(CERTIFICATES_ATTRIBUTE) as? Array<*>
        val leaf = chain?.firstOrNull() as? X509Certificate
        if (!request.isSecure || leaf == null) return CoordinationCaller.Unauthenticated
        val executor = uriNames(leaf)?.singleOrNull()?.takeIf { it in authorized } ?: return CoordinationCaller.Forbidden
        return CoordinationCaller.Executor(executor)
    }

    private fun uriNames(certificate: X509Certificate): List<String>? = runCatching {
        certificate.subjectAlternativeNames.orEmpty()
            .filter { it.getOrNull(0) == URI_NAME }
            .map { it.getOrNull(1) as? String ?: return@runCatching null }
    }.getOrNull()

    private companion object {
        const val CERTIFICATES_ATTRIBUTE = "jakarta.servlet.request.X509Certificate"
        const val URI_NAME = 6
    }
}
