package com.clau.framoryxsrvmedia.coordination

import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.util.Base64
import java.util.UUID
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

internal class CoordinationTestCertificates(private val directory: Path) {
    private val password = UUID.randomUUID().toString()
    private val trust = KeyStore.getInstance("PKCS12").apply { load(null, null) }
    val serverStore: Path get() = directory.resolve("server.p12")
    val trustStore: Path get() = directory.resolve("trust.p12")

    init {
        Files.createDirectories(directory)
        generate("ca", "-ext", "BC:critical=ca:true", "-ext", "KU:critical=keyCertSign,cRLSign")
        val ca = store("ca").getCertificate("ca")
        trust.setCertificateEntry("ca", ca)
        Files.newOutputStream(trustStore).use { trust.store(it, password.toCharArray()) }
        pem("ca.pem", "CERTIFICATE", ca.encoded)

        issue("server", "ca", "DNS:localhost,IP:127.0.0.1", "serverAuth")
        issue("client", "ca", "URI:$EXECUTOR", "clientAuth")
        issue("denied", "ca", "URI:spiffe://framoryx.test/other", "clientAuth")
        issue("ambiguous", "ca", "URI:$EXECUTOR,URI:spiffe://framoryx.test/other", "clientAuth")
        generate("other-ca", "-ext", "BC:critical=ca:true", "-ext", "KU:critical=keyCertSign,cRLSign")
        issue("untrusted", "other-ca", "URI:$EXECUTOR", "clientAuth")
    }

    fun properties() = mapOf(
        "server.ssl.enabled" to "true",
        "server.ssl.client-auth" to "need",
        "server.ssl.bundle" to "coordination-test",
        "spring.ssl.bundle.jks.coordination-test.keystore.location" to serverStore.toUri().toString(),
        "spring.ssl.bundle.jks.coordination-test.keystore.password" to password,
        "spring.ssl.bundle.jks.coordination-test.truststore.location" to trustStore.toUri().toString(),
        "spring.ssl.bundle.jks.coordination-test.truststore.password" to password,
    )

    fun sslContext(identity: String?): SSLContext {
        val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
        val keys = identity?.let {
            KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(store(it), password.toCharArray())
            }.keyManagers
        } ?: emptyArray()
        return SSLContext.getInstance("TLS").apply { init(keys, trustManagers.trustManagers, null) }
    }

    private fun generate(name: String, vararg extensions: String) {
        keytool("-genkeypair", "-keystore", "$name.p12", "-storetype", "PKCS12", "-alias", name,
            "-dname", "CN=$name", "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "2", *extensions)
    }

    private fun issue(name: String, issuer: String, san: String, usage: String) {
        generate(name)
        keytool("-certreq", "-alias", name, "-keystore", "$name.p12", "-file", "$name.csr")
        keytool("-gencert", "-alias", issuer, "-keystore", "$issuer.p12", "-infile", "$name.csr",
            "-outfile", "$name.cer", "-validity", "2", "-ext", "SAN=$san", "-ext", "EKU=$usage", "-ext", "KU=digitalSignature")
        val certificate = Files.newInputStream(directory.resolve("$name.cer")).use {
            CertificateFactory.getInstance("X.509").generateCertificate(it)
        }
        val keys = store(name)
        val privateKey = keys.getKey(name, password.toCharArray())
        val chain = arrayOf<Certificate>(certificate, store(issuer).getCertificate(issuer))
        keys.setKeyEntry(name, privateKey, password.toCharArray(), chain)
        Files.newOutputStream(directory.resolve("$name.p12")).use { keys.store(it, password.toCharArray()) }
        if (name == "client") {
            pem("client.pem", "CERTIFICATE", certificate.encoded)
            pem("client-key.pem", "PRIVATE KEY", privateKey.encoded)
        }
    }

    private fun store(name: String): KeyStore = KeyStore.getInstance(directory.resolve("$name.p12").toFile(), password.toCharArray())

    private fun pem(file: String, type: String, bytes: ByteArray) {
        val encoded = Base64.getMimeEncoder(64, byteArrayOf(10)).encodeToString(bytes)
        Files.writeString(directory.resolve(file), "-----BEGIN $type-----\n$encoded\n-----END $type-----\n")
    }

    private fun keytool(vararg args: String) {
        val executable = Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
        val command = listOf(executable, *args, "-storepass:env", "TEST_STORE_PASSWORD")
        val builder = ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true)
        builder.environment()["TEST_STORE_PASSWORD"] = password
        val process = builder.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { "Falha ao preparar certificado de teste: $output" }
    }

    companion object {
        const val EXECUTOR = "spiffe://framoryx.test/worker/extract"
    }
}
