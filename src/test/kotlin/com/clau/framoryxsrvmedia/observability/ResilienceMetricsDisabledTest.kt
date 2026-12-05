package com.clau.framoryxsrvmedia.observability

import io.github.resilience4j.bulkhead.BulkheadRegistry
import io.github.resilience4j.bulkhead.ThreadPoolBulkheadRegistry
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.ratelimiter.RateLimiterRegistry
import io.github.resilience4j.retry.RetryRegistry
import io.github.resilience4j.timelimiter.TimeLimiterRegistry
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import kotlin.test.assertTrue

@SpringBootTest(
    properties = [
        "resilience4j.circuitbreaker.metrics.enabled=false",
        "resilience4j.retry.metrics.enabled=false",
        "resilience4j.ratelimiter.metrics.enabled=false",
        "resilience4j.bulkhead.metrics.enabled=false",
        "resilience4j.thread-pool-bulkhead.metrics.enabled=false",
        "resilience4j.timelimiter.metrics.enabled=false",
    ],
)
class ResilienceMetricsDisabledTest @Autowired constructor(
    private val meters: MeterRegistry,
    private val circuitBreakers: CircuitBreakerRegistry,
    private val retries: RetryRegistry,
    private val rateLimiters: RateLimiterRegistry,
    private val bulkheads: BulkheadRegistry,
    private val threadPoolBulkheads: ThreadPoolBulkheadRegistry,
    private val timeLimiters: TimeLimiterRegistry,
) {
    @Test
    fun `disabling metrics preserves registries without registering resilience meters`() {
        val name = "metrics-disabled-test"
        circuitBreakers.circuitBreaker(name).executeRunnable { }
        retries.retry(name).executeRunnable { }
        rateLimiters.rateLimiter(name).executeRunnable { }
        bulkheads.bulkhead(name).executeRunnable { }
        threadPoolBulkheads.bulkhead(name)
        timeLimiters.timeLimiter(name)
        assertTrue(meters.meters.none { it.id.name.startsWith("resilience4j.") })
    }
}
