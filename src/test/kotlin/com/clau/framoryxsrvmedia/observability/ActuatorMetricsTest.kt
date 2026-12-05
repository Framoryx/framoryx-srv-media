package com.clau.framoryxsrvmedia.observability

import io.github.resilience4j.bulkhead.BulkheadRegistry
import io.github.resilience4j.bulkhead.ThreadPoolBulkheadRegistry
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.ratelimiter.RateLimiterRegistry
import io.github.resilience4j.retry.RetryConfig
import io.github.resilience4j.retry.RetryRegistry
import io.github.resilience4j.timelimiter.TimeLimiterRegistry
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["management.health.rabbit.enabled=false"],
)
@AutoConfigureMetrics(export = true)
class ActuatorMetricsTest {
    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var meters: MeterRegistry

    @Autowired
    private lateinit var circuitBreakers: CircuitBreakerRegistry

    @Autowired
    private lateinit var retries: RetryRegistry

    @Autowired
    private lateinit var rateLimiters: RateLimiterRegistry

    @Autowired
    private lateinit var bulkheads: BulkheadRegistry

    @Autowired
    private lateinit var threadPoolBulkheads: ThreadPoolBulkheadRegistry

    @Autowired
    private lateinit var timeLimiters: TimeLimiterRegistry

    private val mapper = JsonMapper.builder().build()

    @Test
    fun `actuator exposes all six resilience metric families after real executions`() {
        val name = "actuator-metrics-test"
        val breaker = circuitBreakers.circuitBreaker(name)
        breaker.executeRunnable { }
        assertFailsWith<IllegalStateException> {
            breaker.executeRunnable { throw IllegalStateException("Falha controlada para validar métricas.") }
        }
        val attempts = AtomicInteger()
        val retry = retries.retry(name, RetryConfig.custom<Any>().maxAttempts(2).waitDuration(Duration.ZERO).build())
        retry.executeRunnable {
            if (attempts.incrementAndGet() == 1) throw IllegalStateException("Nova tentativa controlada.")
        }
        assertEquals(2, attempts.get())
        rateLimiters.rateLimiter(name).executeRunnable { }
        bulkheads.bulkhead(name).executeRunnable { }
        threadPoolBulkheads.bulkhead(name).executeCallable { "concluído" }.toCompletableFuture().get(5, TimeUnit.SECONDS)
        timeLimiters.timeLimiter(name).executeFutureSupplier { CompletableFuture.completedFuture("concluído") }

        val names = listOf(
            "resilience4j.circuitbreaker.calls",
            "resilience4j.retry.calls",
            "resilience4j.ratelimiter.available.permissions",
            "resilience4j.bulkhead.available.concurrent.calls",
            "resilience4j.bulkhead.queue.depth",
            "resilience4j.timelimiter.calls",
        )
        HttpClient.newHttpClient().use { client ->
            names.forEach { metric ->
                val response = get(client, "/actuator/metrics/$metric?tag=name:$name")
                assertEquals(200, response.statusCode(), metric)
                val body = mapper.readValue(response.body(), Map::class.java)
                assertEquals(metric, body["name"])
                assertTrue((body["measurements"] as List<*>).isNotEmpty(), metric)
            }
            val listing = get(client, "/actuator/metrics")
            assertEquals(200, listing.statusCode())
            val available = mapper.readValue(listing.body(), Map::class.java)["names"] as List<*>
            names.forEach { assertTrue(it in available, it) }
            val scrape = get(client, "/actuator/prometheus")
            assertEquals(200, scrape.statusCode())
            assertTrue(scrape.headers().firstValue("Content-Type").orElseThrow().contains("text/plain"))
            assertTrue(scrape.body().contains("resilience4j_circuitbreaker_calls_seconds_count"))
            assertTrue(scrape.body().contains("resilience4j_retry_calls_total"))
            assertTrue(scrape.body().contains("name=\"$name\""))
        }
        assertEquals(1L, meters.get("resilience4j.circuitbreaker.calls").tags("name", name, "kind", "successful").timer().count())
        assertEquals(1L, meters.get("resilience4j.circuitbreaker.calls").tags("name", name, "kind", "failed").timer().count())
        assertEquals(1.0, meters.get("resilience4j.retry.calls").tags("name", name, "kind", "successful_with_retry").functionCounter().count())
    }

    @Test
    fun `health probes are available without exposing operational internals or write endpoints`() {
        HttpClient.newHttpClient().use { client ->
            for (path in listOf("/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness")) {
                val response = get(client, path)
                assertEquals(200, response.statusCode(), path)
                val body = mapper.readValue(response.body(), Map::class.java)
                assertEquals("UP", body["status"])
                assertTrue("components" !in body)
                assertTrue("details" !in body)
            }
            val links = get(client, "/actuator")
            assertEquals(200, links.statusCode())
            val body = mapper.readValue(links.body(), Map::class.java)
            val exposed = assertNotNull(body["_links"] as? Map<*, *>)
            assertEquals(setOf("self", "health", "health-path", "metrics", "metrics-requiredMetricName", "prometheus"), exposed.keys)
            for (endpoint in listOf("env", "beans", "heapdump", "threaddump", "loggers", "shutdown")) {
                assertEquals(404, get(client, "/actuator/$endpoint").statusCode(), endpoint)
            }
            val post = HttpRequest.newBuilder(URI("http://localhost:$port/actuator/metrics")).POST(HttpRequest.BodyPublishers.noBody()).build()
            assertEquals(405, client.send(post, HttpResponse.BodyHandlers.ofString()).statusCode())
        }
    }

    private fun get(client: HttpClient, path: String): HttpResponse<String> =
        client.send(HttpRequest.newBuilder(URI("http://localhost:$port$path")).GET().build(), HttpResponse.BodyHandlers.ofString())
}
