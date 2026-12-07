package com.clau.framoryxsrvmedia.adapter.out.persistence

import com.clau.framoryxsrvmedia.application.exception.PublicationFailure
import com.clau.framoryxsrvmedia.application.message.DispatchContext
import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch
import com.clau.framoryxsrvmedia.application.message.OutboxClaim
import com.clau.framoryxsrvmedia.application.port.out.ExtractionOutbox
import org.slf4j.event.Level
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Duration
import java.util.UUID

class PostgresExtractionOutbox(
    private val jdbc: JdbcClient,
    private val database: DatabaseExecutor,
) : ExtractionOutbox {
    override fun claim(lease: Duration): OutboxClaim? {
        requireIndependentOperation()
        val milliseconds = milliseconds(lease)
        val token = UUID.randomUUID()
        return database.transaction("claim-extraction-dispatch", successLevel = Level.DEBUG) {
            jdbc.sql("""
                WITH candidate AS (
                    SELECT message_id FROM extraction_dispatch_intents
                    WHERE context_version = 1 AND published_at IS NULL
                        AND available_at <= clock_timestamp()
                        AND (lease_until IS NULL OR lease_until <= clock_timestamp())
                    ORDER BY available_at, created_at_seconds, created_at_nanos, message_id
                    FOR UPDATE SKIP LOCKED
                    LIMIT 1
                )
                UPDATE extraction_dispatch_intents AS intent
                SET claim_token = :token,
                    lease_until = clock_timestamp() + :milliseconds * INTERVAL '1 millisecond',
                    delivery_attempts = delivery_attempts + 1
                FROM candidate
                WHERE intent.message_id = candidate.message_id
                RETURNING intent.*
            """.trimIndent()).param("token", token).param("milliseconds", milliseconds)
                .query { row, _ ->
                    OutboxClaim(
                        ExtractionDispatch(row.getString("message_id"), row.getString("job_id")),
                        DispatchContext(
                            row.getString("correlation_id"), row.getString("journal_id"), row.getString("session_id"),
                            row.getString("traceparent"), row.getString("tracestate"),
                        ),
                        row.getObject("claim_token", UUID::class.java),
                    )
                }.optional().orElse(null)
        }
    }

    override fun published(claim: OutboxClaim): Boolean = transition(claim, "confirm-extraction-dispatch", """
        published_at = clock_timestamp(), claim_token = NULL, lease_until = NULL, last_failure = NULL
    """.trimIndent())

    override fun retry(claim: OutboxClaim, failure: PublicationFailure, delay: Duration): Boolean {
        val milliseconds = milliseconds(delay)
        return transition(claim, "defer-extraction-dispatch", """
            available_at = clock_timestamp() + :milliseconds * INTERVAL '1 millisecond',
            claim_token = NULL, lease_until = NULL, last_failure = :failure
        """.trimIndent(), mapOf("milliseconds" to milliseconds, "failure" to failure.name))
    }

    private fun transition(claim: OutboxClaim, operation: String, assignments: String, parameters: Map<String, Any> = emptyMap()): Boolean =
        independent(operation) {
            jdbc.sql("""
                UPDATE extraction_dispatch_intents SET $assignments
                WHERE message_id = :message AND claim_token = :token
                    AND lease_until > clock_timestamp() AND published_at IS NULL
            """.trimIndent()).params(parameters).param("message", claim.dispatch.messageId).param("token", claim.token).update() == 1
        }

    private fun independent(operation: String, action: () -> Boolean): Boolean {
        requireIndependentOperation()
        return checkNotNull(database.transaction(operation, action = action))
    }

    private fun requireIndependentOperation() {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "A operação da outbox exige execução fora de uma transação existente."
        }
    }

    private fun milliseconds(duration: Duration): Long {
        require(duration > Duration.ZERO && duration.nano % 1_000_000 == 0) {
            "O prazo técnico deve ser positivo e representável em milissegundos inteiros."
        }
        return try {
            duration.toMillis()
        } catch (failure: ArithmeticException) {
            throw IllegalArgumentException("O prazo técnico excede a capacidade em milissegundos.", failure)
        }
    }
}
