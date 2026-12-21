package com.clau.framoryxsrvmedia.coordination

import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(CoordinationOutcomesMutualTlsTest.UseCases::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class CoordinationOutcomesMutualTlsTest {
    @LocalServerPort
    private var port: Int = 0

    @Test
    @Order(1)
    fun `identity checks precede outcome operations and do not change state`() {
        assertProblem(call("denied", "complete", "ExtractionResultExample"), 403, "forbidden")
        assertProblem(call("ambiguous", "fail", "FailureRequestExample"), 403, "forbidden")
        assertFailsWith<IOException> { call(null, "complete", "ExtractionResultExample") }
        assertEquals(0, fixture.store.session.completions + fixture.store.session.failureReports)
    }

    @Test
    @Order(2)
    fun `outcome bodies must be JSON within the size limit`() {
        val result = CoordinationExamples.json.writeValueAsBytes(CoordinationExamples.example("ExtractionResultExample"))
        assertProblem(send("client", "complete", result, "text/plain"), 400, "invalid_request")
        assertProblem(send("client", "fail", ByteArray(64 * 1024 + 1) { ' '.code.toByte() }), 400, "invalid_request")
    }

    @Test
    @Order(3)
    fun `authorized executor records the technical completion acceptance and replays it`() {
        assertJson(call("client", "acquire", "AcquisitionRequestExample"), 200, "ActiveAssignmentExample")
        fixture.store.session.observedAt = Instant.parse("2026-11-30T12:00:30Z")
        assertJson(call("client", "complete", "ExtractionResultExample"), 200, "CompletedExecutionExample")
        fixture.store.session.observedAt = Instant.parse("2026-11-30T13:00:00Z")
        assertJson(call("client", "complete", "ExtractionResultExample"), 200, "CompletedExecutionExample")
        assertJson(call("client", "lookup", "LookupRequestExample"), 200, "CompletedExecutionExample")
        assertProblem(call("client", "fail", "FailureRequestExample"), 409, "attempt_obsolete")
        assertEquals(1, fixture.store.session.completions)
        assertEquals(0, fixture.store.session.failureReports)
    }

    private fun call(identity: String?, operation: String, example: String) =
        send(identity, operation, CoordinationExamples.json.writeValueAsBytes(CoordinationExamples.example(example)))

    private fun send(identity: String?, operation: String, body: ByteArray, contentType: String = "application/json"): HttpResponse<String> {
        val client = HttpClient.newBuilder().sslContext(certificates.sslContext(identity)).connectTimeout(Duration.ofSeconds(5)).build()
        val request = HttpRequest.newBuilder(URI("https://localhost:$port/internal/v1/extraction-coordination/$operation"))
            .header("Content-Type", contentType).timeout(Duration.ofSeconds(10))
            .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
        return client.use { it.send(request, HttpResponse.BodyHandlers.ofString()) }
    }

    private fun assertJson(response: HttpResponse<String>, status: Int, example: String) {
        assertEquals(status, response.statusCode(), response.body())
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null))
        assertEquals(CoordinationExamples.example(example), CoordinationExamples.json.readTree(response.body()))
    }

    private fun assertProblem(response: HttpResponse<String>, status: Int, code: String) {
        assertEquals(status, response.statusCode(), response.body())
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"))
        val problem: JsonNode = CoordinationExamples.json.readTree(response.body())
        assertEquals(code, problem.path("code").stringValue())
        assertEquals(status, problem.path("status").intValue())
    }

    @TestConfiguration(proxyBeanMethods = false)
    class UseCases {
        @Bean
        fun acquireExtraction() = fixture.acquire

        @Bean
        fun lookupExtraction() = fixture.lookup

        @Bean
        fun renewExtraction() = fixture.renew

        @Bean
        fun completeExtraction() = fixture.complete

        @Bean
        fun failExtraction() = fixture.fail
    }

    companion object {
        private val certificates = CoordinationTestCertificates(Files.createTempDirectory("coordination-outcomes-mtls"))
        private val fixture = CoordinationExchangeFixture()

        @JvmStatic
        @DynamicPropertySource
        fun mutualTls(registry: DynamicPropertyRegistry) {
            certificates.properties().forEach { (name, value) -> registry.add(name) { value } }
            registry.add("framoryx.coordination.http.enabled") { "true" }
            registry.add("framoryx.coordination.http.outcomes-enabled") { "true" }
            registry.add("framoryx.coordination.http.executors[0]") { CoordinationTestCertificates.EXECUTOR }
        }
    }
}
