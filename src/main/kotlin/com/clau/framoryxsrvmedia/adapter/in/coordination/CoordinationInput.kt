package com.clau.framoryxsrvmedia.adapter.`in`.coordination

import com.clau.framoryxsrvmedia.application.coordination.AcquisitionRequest
import com.clau.framoryxsrvmedia.application.coordination.AttemptRequest
import com.clau.framoryxsrvmedia.application.coordination.CompletionRequest
import com.clau.framoryxsrvmedia.application.coordination.FailureRequest
import com.clau.framoryxsrvmedia.domain.validation.validateIdentifier
import com.clau.framoryxsrvmedia.domain.valueobject.ExtractionResult
import com.clau.framoryxsrvmedia.domain.valueobject.FailureReport
import com.clau.framoryxsrvmedia.domain.valueobject.ObjectReference
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration

internal class InvalidCoordinationPayload : RuntimeException()

internal object CoordinationInput {
    private val mapper = JsonMapper.builder()
        .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()

    fun acquisition(body: ByteArray, executorId: String): AcquisitionRequest =
        read(body, "jobId", "acquisitionKey").let {
            AcquisitionRequest(it.text("jobId"), it.text("acquisitionKey"), executorId)
        }

    fun lookup(body: ByteArray): String = read(body, "jobId").text("jobId").also {
        validateIdentifier(it, "O identificador da extração")
    }

    fun attempt(body: ByteArray, executorId: String): AttemptRequest = read(body, "jobId", "attemptId").let {
        AttemptRequest(it.text("jobId"), it.text("attemptId"), executorId)
    }

    fun completion(body: ByteArray, executorId: String): CompletionRequest {
        val fields = read(body, "jobId", "videoId", "attemptId", "archive", "frameCount", "archiveSizeBytes", "processingDurationNs")
        val archive = fields.path("archive").fields("bucket", "key", "versionId")
        val reference = ObjectReference(archive.text("bucket"), archive.text("key"), if (archive.has("versionId")) archive.text("versionId") else null)
        val result = ExtractionResult(
            fields.text("jobId"), fields.text("videoId"), fields.text("attemptId"), reference,
            fields.integer("frameCount"), fields.integer("archiveSizeBytes"), Duration.ofNanos(fields.integer("processingDurationNs")),
        )
        return CompletionRequest(result, executorId)
    }

    fun failure(body: ByteArray, executorId: String): FailureRequest {
        val fields = read(body, "jobId", "attemptId", "failure")
        val failure = fields.path("failure").fields("code", "message")
        return FailureRequest(FailureReport(fields.text("jobId"), fields.text("attemptId"), failure.text("code"), failure.text("message")), executorId)
    }

    private fun read(body: ByteArray, vararg allowed: String): JsonNode =
        mapper.readTree(body.decodeToString(throwOnInvalidSequence = true)).fields(*allowed)

    private fun JsonNode.fields(vararg allowed: String): JsonNode {
        if (!isObject || propertyNames().any { it !in allowed }) throw InvalidCoordinationPayload()
        return this
    }

    private fun JsonNode.text(name: String): String {
        val value = path(name)
        if (!value.isString) throw InvalidCoordinationPayload()
        return value.stringValue().also { text ->
            if (text.codePoints().anyMatch { it in 0xD800..0xDFFF }) throw InvalidCoordinationPayload()
        }
    }

    private fun JsonNode.integer(name: String): Long {
        val value = path(name)
        if (!value.isIntegralNumber || !value.canConvertToLong()) throw InvalidCoordinationPayload()
        return value.longValue()
    }
}
