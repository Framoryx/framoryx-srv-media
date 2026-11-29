package com.clau.framoryxsrvmedia.adapter.out.broker.publisher

import com.clau.framoryxsrvmedia.adapter.observability.IntegrationExecutor
import com.clau.framoryxsrvmedia.adapter.observability.RequestContextHeaders
import com.clau.framoryxsrvmedia.adapter.out.broker.config.ExtractionRabbitMQProperties
import com.clau.framoryxsrvmedia.adapter.out.broker.message.ExtractionRequestedMessage
import com.clau.framoryxsrvmedia.application.exception.MessagePublicationException
import com.clau.framoryxsrvmedia.application.exception.PublicationFailure
import com.clau.framoryxsrvmedia.application.message.ExtractionDispatch
import com.clau.framoryxsrvmedia.application.port.out.ExtractionDispatcher
import org.springframework.amqp.core.Message
import org.springframework.amqp.core.MessageDeliveryMode
import org.springframework.amqp.core.MessageProperties
import org.springframework.amqp.rabbit.connection.CorrelationData
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@Component
class RabbitMQExtractionPublisher(
    private val template: RabbitTemplate,
    private val properties: ExtractionRabbitMQProperties,
    private val jsonMapper: JsonMapper,
    private val executor: IntegrationExecutor,
) : ExtractionDispatcher {
    init {
        require(template.connectionFactory?.isPublisherConfirms == true) { "O publisher exige confirms correlacionados." }
        require(template.connectionFactory?.isPublisherReturns == true) { "O publisher exige publisher returns." }
    }

    override fun dispatch(request: ExtractionDispatch) {
        val correlation = CorrelationData(UUID.randomUUID().toString())
        executor.execute(
            system = "rabbitmq",
            operation = "extraction.publish",
            context = mapOf(
                "jobId" to request.jobId,
                "messageId" to request.messageId,
                "publicationId" to correlation.id,
                "exchange" to properties.exchange,
                "routingKey" to properties.routingKey,
            ),
        ) {
            val message = message(request)
            try {
                template.send(properties.exchange, properties.routingKey, message, correlation)
                confirm(correlation)
            } catch (ex: MessagePublicationException) {
                throw ex
            } catch (ex: InterruptedException) {
                Thread.currentThread().interrupt()
                throw unknown("A espera pela confirmação foi interrompida; o resultado da publicação é incerto.", ex)
            } catch (ex: TimeoutException) {
                rejectReturned(correlation)
                throw unknown("A confirmação não chegou no prazo; o resultado da publicação é incerto.", ex)
            } catch (ex: ExecutionException) {
                throw unknown("Não foi possível confirmar a publicação; o resultado é incerto.", ex.cause ?: ex)
            } catch (ex: Exception) {
                throw unknown("A comunicação com o broker falhou; o resultado da publicação é incerto.", ex)
            }
        }
    }

    private fun message(request: ExtractionDispatch): Message {
        try {
            require(request.messageId.toByteArray(Charsets.UTF_8).size <= 255) {
                "O identificador da mensagem excede 255 bytes UTF-8 permitidos pelo AMQP."
            }
            val body = jsonMapper.writeValueAsBytes(ExtractionRequestedMessage(request.jobId))
            val headers = MessageProperties().apply {
                messageId = request.messageId
                type = "framoryx.extraction.requested.v1"
                contentType = MessageProperties.CONTENT_TYPE_JSON
                contentEncoding = "UTF-8"
                deliveryMode = MessageDeliveryMode.PERSISTENT
                this.headers.putAll(RequestContextHeaders.current())
            }
            return Message(body, headers).also {
                require(template.isMandatoryFor(it) == true) { "O publisher exige publicação mandatory." }
            }
        } catch (ex: Exception) {
            throw MessagePublicationException(
                PublicationFailure.NOT_SENT,
                "Não foi possível preparar a mensagem de extração para publicação.",
                ex,
            )
        }
    }

    private fun confirm(correlation: CorrelationData) {
        val confirm = correlation.future.get(properties.confirmTimeout.toNanos(), TimeUnit.NANOSECONDS)
        rejectReturned(correlation)
        if (!confirm.ack()) {
            throw MessagePublicationException(PublicationFailure.REJECTED, "O broker não confirmou o aceite da mensagem de extração.")
        }
    }

    private fun rejectReturned(correlation: CorrelationData) {
        if (correlation.returned != null) {
            throw MessagePublicationException(PublicationFailure.UNROUTABLE, "A mensagem de extração não encontrou uma rota no broker.")
        }
    }

    private fun unknown(message: String, cause: Throwable) =
        MessagePublicationException(PublicationFailure.UNKNOWN, message, cause)
}
