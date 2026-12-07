# Contrato AMQP — solicitação de extração v1

Estado: contrato emitido pelo publisher deste serviço; consumidor Go ainda não implementado. Não representa processamento ponta a ponta ou aceite de resultado pelo serviço. O fluxo interno registra job e intenção antes da publicação, conforme a [RFC de outbox](../rfcs/0001-solicitacao-outbox.md).

## Identidade e conteúdo

O serviço publica um aviso para processar um job existente. A mensagem referencia o estado oficial pelo `jobId`; não transporta credenciais, referências do original, opções de extração, destino, tentativa ou lease. A autoridade desses dados permanece no serviço de mídia.

```json
{
  "schemaVersion": 1,
  "jobId": "job-123"
}
```

O [JSON Schema](extraction-requested-v1.schema.json) descreve o corpo. A versão é fixa em 1, `jobId` é string opaca não branca e espaços válidos são preservados. Não há default de job nem exigência de UUID. O consumidor deverá validar versão/campos/tipos e não interpretar o schema como autorização. O schema usa o conjunto explícito de espaços reconhecidos por Kotlin/JDK, evitando diferenças do atalho `\S` de ECMAScript. Uma regressão compara os caracteres BMP com `isNotBlank`; o futuro consumidor Go também precisará alinhar essa semântica.

| Propriedade AMQP | Valor |
|---|---|
| `message_id` | Identidade estável do despacho, fornecida pelo chamador |
| `type` | `framoryx.extraction.requested.v1` |
| `content_type` | `application/json` |
| `content_encoding` | `UTF-8` |
| `delivery_mode` | Persistente |

O limite de `message_id` é técnico do AMQP shortstr: até 255 bytes UTF-8. Não confundir bytes com quantidade de caracteres. O `jobId` permanece no JSON e não herda esse limite. A aplicação fornece ambos os IDs; o publisher não gera outra identidade lógica a cada publicação.

Reentrega e republicação devem preservar `message_id`. Duas publicações com esse mesmo ID continuam podendo produzir duas mensagens no RabbitMQ: o broker não oferece deduplicação por essa propriedade. Cada chamada cria uma identidade de correlação de confirm própria, para que tentativas de transporte concorrentes não disputem o mesmo retorno. A chave de aquisição identifica uma chamada lógica de um executor e não deve ser derivada somente do message_id, jobId ou requestId: executores de entregas duplicadas não podem compartilhar a mesma autorização. A identidade da mensagem permanece útil para correlacionar despacho e deduplicação, mas não transfere posse. O consumidor e o fluxo completo ainda não foram implementados. Veja o [contrato de coordenação](extraction-coordination.md).

## Roteamento e contexto

Fila, exchange direta e routing key vêm de `framoryx.rabbitmq.extraction`. O publisher usa publicação mandatory. Os nomes padrão permanecem documentados no README.

| Header AMQP | Origem |
|---|---|
| `traceparent` / `tracestate`, quando aplicável | Instrumentação nativa RabbitTemplate/Micrometer |
| `x-correlation-id` | Contexto MDC da operação |
| `x-journal-id` | Contexto MDC da operação |
| `x-session-id` | Contexto MDC da operação |

Os headers AMQP customizados usam nomes canônicos em minúsculas, pois o transporte diferencia maiúsculas e minúsculas. HTTP mantém sua semântica de nomes sem distinção de caixa. `requestId`, `traceId` e `spanId` não são campos do corpo nem headers customizados paralelos. O requestId local não é reutilizado por outro serviço/tentativa. Sem contexto customizado completo (requestId, correlationId, journalId e sessionId), os três headers são omitidos; o publisher não inventa sessão ou journal. O executor cria/restaura um span interno pelo tracer existente, e o RabbitTemplate instrumentado cria seu span de publicação filho e injeta W3C.

O Go atual valida correlationId como UUID e ainda não modela journal/session; este incremento não altera o worker. A integração completa precisará alinhar a aceitação dos IDs opacos permitidos pelo serviço Spring, os novos headers e a confiança da origem. Os IDs não concedem autorização e não são labels de métricas.

## Resultado da publicação

`ExtractionDispatcher.dispatch(ExtractionDispatch)` retorna normalmente somente após confirm positivo e ausência de return. Isso representa aceite pelo broker sem devolução observada; não comprova que um worker consumiu, concluiu ou registrou o resultado.

| Falha | Significado |
|---|---|
| `NOT_SENT` | Falha local de preparação/validação, antes de chamar o transporte |
| `UNROUTABLE` | Broker devolveu a publicação, inclusive quando o confirm foi positivo |
| `REJECTED` | Confirm negativo do broker |
| `UNKNOWN` | Timeout, interrupção, erro de confirmação ou comunicação: o aceite pode ter ocorrido |

As falhas usam `MessagePublicationException.failure`, sem status HTTP embutido. A espera usa `framoryx.rabbitmq.extraction.confirm-timeout`, configurável por `RABBIT_MQ_CONFIRM_TIMEOUT`, com default operacional de 10 segundos e representação positiva int64 em nanossegundos. Interrupção preserva o sinal da thread. Um return já observado prevalece também se o confirm expirar depois; sem essa evidência, timeout permanece UNKNOWN. O adapter não repete automaticamente nem transforma incerteza em prova de rollback.

Conexão, confirms correlacionados, returns e mandatory são pré-condições do publisher. A configuração exige confirms/returns e a preparação verifica mandatory para a mensagem. Desabilitar esses mecanismos não pode transformar publicação sem rota em sucesso silencioso.

`SubmitExtraction` grava job e intenção com contexto durável; `RelayExtraction` chama este publisher somente após reivindicar uma intenção confirmada no banco. Confirmação marca publicação, não processamento. As quatro falhas tipadas reagendam o mesmo `message_id`; falhas incertas e a janela confirm–gravação podem produzir duplicatas. Reserva técnica, fencing e configuração estão na [RFC 0001](../rfcs/0001-solicitacao-outbox.md).

Aquisição/ACK do consumidor, autenticação, coordenação de tentativas, retenção da outbox, limite de tentativas e DLQ continuam pendentes. O relay automático permanece desabilitado por padrão.

## Logs e testes

As falhas tipadas de integração expõem `exception.code` no log (NOT_SENT, UNROUTABLE, REJECTED ou UNKNOWN para publicação), além de `exception.type`; o executor conhece somente a base genérica `IntegrationException`, sem dependência de RabbitMQ ou definição de regras HTTP/retry.

O adapter não declara logger nem repete logs por etapa. `IntegrationExecutor` registra início em DEBUG e um terminal INFO/ERROR, duração monotônica, integração/operação e metadados seguros em `context.*` (job, mensagem, publicação, exchange e routing key). O Logback acrescenta os IDs a partir do MDC. Payload, credenciais e valores de retorno não são registrados pelo executor. O span interno é encerrado em sucesso/erro e o contexto anterior é restaurado; falhas, inclusive Error, são relançadas sem reclassificação pelo executor.

O escopo de tentativa do relay centraliza span, evento terminal e métrica, sem aspecto genérico sobre todos os métodos e sem logs repetidos em cada adapter. O caso de uso permanece independente dos frameworks. O executor é síncrono; clientes assíncronos precisam aguardar a conclusão dentro do escopo ou ter executor apropriado para esse modelo.

Testes unitários verificam confirmações positivas/negativas, return com ACK, timeout, falha de conexão, confirmação excepcional, interrupção, estabilidade da identidade e limite UTF-8. Testes com broker real verificam JSON/propriedades, headers customizados, W3C nativo, logs JSON com MDC, retorno sem rota e duplicatas possíveis. Os testes de transporte usam o broker temporário da tarefa `rabbitmqIntegrationTest`.

Referência: [garantia de return antes do confirm no Spring AMQP](https://docs.spring.io/spring-amqp/api/org/springframework/amqp/rabbit/connection/CorrelationData.html).
