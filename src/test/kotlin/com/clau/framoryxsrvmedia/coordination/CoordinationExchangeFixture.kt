package com.clau.framoryxsrvmedia.coordination

import com.clau.framoryxsrvmedia.adapter.`in`.coordination.CoordinationExchange
import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import com.clau.framoryxsrvmedia.application.coordination.CoordinationSessionFake
import com.clau.framoryxsrvmedia.application.coordination.CoordinationStoreFake
import com.clau.framoryxsrvmedia.application.coordination.RecordingCoordinationObserver
import com.clau.framoryxsrvmedia.application.coordination.RecoveryPolicy
import com.clau.framoryxsrvmedia.application.usecase.AcquireExtraction
import com.clau.framoryxsrvmedia.application.usecase.CompleteExtraction
import com.clau.framoryxsrvmedia.application.usecase.FailExtraction
import com.clau.framoryxsrvmedia.application.usecase.LookupExtraction
import com.clau.framoryxsrvmedia.application.usecase.RenewExtraction
import com.clau.framoryxsrvmedia.domain.entity.ExtractionJob
import com.clau.framoryxsrvmedia.domain.enums.ExtractionMode
import com.clau.framoryxsrvmedia.domain.enums.ImageFormat
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionOptions
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import com.clau.framoryxsrvmedia.domain.valueobject.VideoSegment
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal object CoordinationExamples {
    val json = JsonMapper.builder().build()
    private val examples: JsonNode by lazy {
        Files.newBufferedReader(Path.of("docs/contracts/extraction-coordination.openapi.yaml")).use { reader ->
            val document = Yaml(SafeConstructor(LoaderOptions())).load<Map<String, Any>>(reader)
            json.readTree(json.writeValueAsBytes(document)).at("/components/examples")
        }
    }

    fun example(name: String): JsonNode = examples.required(name).required("value")
}

internal class CoordinationExchangeFixture(
    val jobId: String = "job-42",
    videoId: String = "video-7",
    attemptId: String = "attempt-3",
    options: ExtractionOptions = ExtractionOptions(
        ExtractionMode.SAMPLING,
        listOf(
            VideoSegment(Duration.ZERO, Duration.ofSeconds(30)),
            VideoSegment(Duration.ofSeconds(30), Duration.ofSeconds(45)),
        ),
        ImageFormat.PNG,
        Duration.ofSeconds(10),
    ),
    sourceVersion: String? = "versao-origem",
    now: Instant = Instant.parse("2026-11-30T11:59:00Z"),
    recovery: RecoveryPolicy = RecoveryPolicy.Disabled,
) {
    val observer = RecordingCoordinationObserver()
    val store = CoordinationStoreFake(CoordinationSessionFake(
        ExtractionJob(jobId, videoId, "solicitante", options, now),
        ObjectReference("originais-exemplo", "videos/$videoId/original.mp4", sourceVersion),
        now,
    ))
    private val lease = Duration.ofMinutes(2)
    val acquire = AcquireExtraction(store, { ObjectReference("resultados-exemplo", "jobs/$jobId/$attemptId/frames.zip") }, { attemptId }, observer, lease, recovery)
    val lookup = LookupExtraction(store, observer)
    val renew = RenewExtraction(store, observer, lease)
    val complete = CompleteExtraction(store, observer)
    val fail = FailExtraction(store, observer)
    private val exchange = CoordinationExchange(acquire, lookup, renew, complete, fail)

    fun execute(operation: CoordinationOperation, body: ByteArray, executor: String = "worker-1") =
        exchange.execute(operation, executor, body)

    fun execute(operation: CoordinationOperation, body: JsonNode, executor: String = "worker-1") =
        execute(operation, CoordinationExamples.json.writeValueAsBytes(body), executor)

    fun callExample(operation: CoordinationOperation, name: String, executor: String = "worker-1") =
        execute(operation, CoordinationExamples.example(name), executor)
}

internal fun assertSuccess(response: ResponseEntity<Map<String, Any>>, expected: JsonNode) {
    assertEquals(200, response.statusCode.value())
    assertEquals(MediaType.APPLICATION_JSON, response.headers.contentType)
    assertEquals("no-store", response.headers.cacheControl)
    val actual = CoordinationExamples.json.readTree(CoordinationExamples.json.writeValueAsBytes(response.body))
    assertEquals(CoordinationExamples.json.readTree(CoordinationExamples.json.writeValueAsBytes(expected)), actual)
}

internal fun assertProblem(response: ResponseEntity<Map<String, Any>>, status: Int, code: String) {
    assertEquals(status, response.statusCode.value())
    assertEquals(MediaType.APPLICATION_PROBLEM_JSON, response.headers.contentType)
    assertEquals("no-store", response.headers.cacheControl)
    val problem = requireNotNull(response.body)
    assertEquals(status, problem["status"])
    assertEquals(code, problem["code"])
    assertEquals("about:blank", problem["type"]?.toString())
    assertTrue((problem["title"] as String).isNotBlank())
    assertTrue((problem["detail"] as String).isNotBlank())
    assertTrue(problem.keys.all { it in setOf("type", "title", "status", "code", "detail", "instance") })
}
