package com.clau.framoryxsrvmedia.adapter.`in`.coordination

import com.clau.framoryxsrvmedia.application.coordination.CoordinationOperation
import com.clau.framoryxsrvmedia.application.exception.PersistenceException
import com.clau.framoryxsrvmedia.application.usecase.AcquireExtraction
import com.clau.framoryxsrvmedia.application.usecase.CompleteExtraction
import com.clau.framoryxsrvmedia.application.usecase.FailExtraction
import com.clau.framoryxsrvmedia.application.usecase.LookupExtraction
import com.clau.framoryxsrvmedia.application.usecase.RenewExtraction
import com.clau.framoryxsrvmedia.domain.exception.DomainValidationException
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.TransientDataAccessException
import org.springframework.http.ResponseEntity
import org.springframework.transaction.CannotCreateTransactionException
import tools.jackson.core.JacksonException
import java.nio.charset.CharacterCodingException

internal class CoordinationExchange(
    private val acquire: AcquireExtraction,
    private val lookup: LookupExtraction,
    private val renew: RenewExtraction,
    private val complete: CompleteExtraction,
    private val fail: FailExtraction,
) {
    fun execute(operation: CoordinationOperation, executorId: String, body: ByteArray): ResponseEntity<Map<String, Any>> {
        if (executorId.isBlank()) return CoordinationProblem.UNAUTHENTICATED.response()
        return when (operation) {
            CoordinationOperation.ACQUIRE -> dispatch({ CoordinationInput.acquisition(body, executorId) }) {
                acquire.acquire(it).response()
            }
            CoordinationOperation.LOOKUP -> dispatch({ CoordinationInput.lookup(body) }) { jobId ->
                lookup.lookup(jobId).response(jobId)
            }
            CoordinationOperation.RENEW -> dispatch({ CoordinationInput.attempt(body, executorId) }) {
                renew.renew(it).response()
            }
            CoordinationOperation.COMPLETE -> dispatch({ CoordinationInput.completion(body, executorId) }) {
                complete.complete(it).response()
            }
            CoordinationOperation.FAIL -> dispatch({ CoordinationInput.failure(body, executorId) }) {
                fail.fail(it).response()
            }
        }
    }

    private inline fun <T> dispatch(decode: () -> T, invoke: (T) -> CoordinationResponse): CoordinationResponse {
        val request = try {
            decode()
        } catch (failure: Exception) {
            return when (failure) {
                is InvalidCoordinationPayload, is DomainValidationException, is JacksonException, is CharacterCodingException ->
                    CoordinationProblem.INVALID_REQUEST.response()
                else -> throw failure
            }
        }
        return try {
            invoke(request)
        } catch (failure: PersistenceException) {
            val unavailable = generateSequence(failure.cause) { it.cause }.any {
                it is DataAccessResourceFailureException || it is TransientDataAccessException || it is CannotCreateTransactionException
            }
            if (unavailable) CoordinationProblem.COORDINATION_UNAVAILABLE.response() else CoordinationProblem.INTERNAL_ERROR.response()
        } catch (_: RuntimeException) {
            CoordinationProblem.INTERNAL_ERROR.response()
        }
    }
}
