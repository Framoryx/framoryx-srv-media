package com.clau.framoryxsrvmedia.coordination

import com.clau.framoryxsrvmedia.adapter.`in`.coordination.CoordinationCaller
import com.clau.framoryxsrvmedia.adapter.`in`.coordination.CoordinationIdentity
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import kotlin.test.assertEquals

class CoordinationIdentityTest {
    private val identity = CoordinationIdentity(listOf(CoordinationTestCertificates.EXECUTOR))

    @Test
    fun `requests without TLS or without a client certificate are unauthenticated`() {
        assertEquals(CoordinationCaller.Unauthenticated, identity.resolve(MockHttpServletRequest()))
        val secure = MockHttpServletRequest().apply { isSecure = true }
        assertEquals(CoordinationCaller.Unauthenticated, identity.resolve(secure))
        secure.setAttribute("jakarta.servlet.request.X509Certificate", arrayOf("não é certificado"))
        assertEquals(CoordinationCaller.Unauthenticated, identity.resolve(secure))
    }
}
