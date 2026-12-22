# ADR 0003 — Contexto durável de rastreabilidade, logs e traces no relay

- Estado: aceita e implementada no fluxo interno.
- Data: 06/12/2026.
- Relacionados: [ADR 0002](0002-publicacao-outbox.md), [RFC 0001](../rfcs/0001-solicitacao-outbox.md), [logs estruturados](../logging.md), [contrato AMQP v1](../contracts/extraction-requested-v1.md).

## Contexto

Na publicação síncrona, os IDs da operação vêm do MDC da requisição e o trace W3C é injetado pela instrumentação nativa do RabbitTemplate. Com outbox, a publicação acontece depois, em outra thread e possivelmente em outra instância. Sem registrar o contexto, a mensagem sairia sem `x-correlation-id`, `x-journal-id` e `x-session-id`, e o trace da solicitação ficaria desconectado da publicação.

## Decisão

1. A intenção guarda um contexto versionado, versão 1, com:

   | Campo | Obrigatório | Origem |
   |---|---|---|
   | `correlationId` | Sim | Contexto da operação que registrou a solicitação |
   | `journalId` | Sim | Idem |
   | `sessionId` | Sim | Idem |
   | `traceparent` | Não | Span ativo no registro, formato W3C |
   | `tracestate` | Não, e só com `traceparent` | Idem |

2. `requestId` não é persistido. Cada tentativa de publicação do relay gera um `requestId` novo, porque identifica uma execução e não a solicitação.
3. Não são gravados no banco nem nos logs: payloads, credenciais, segredos, cabeçalhos de autorização ou `baggage` arbitrária.
4. Ao publicar, o relay restaura o contexto na seguinte ordem: coloca os IDs no MDC; cria um span Micrometer cujo pai é extraído do `traceparent`/`tracestate` gravado, ou um novo trace raiz se o contexto não tiver `traceparent`; publica pelo RabbitTemplate com observação nativa, que cria o span de produtor e injeta o W3C no header.
5. `traceId` e `spanId` nunca são inventados ou copiados para campos próprios: vêm do tracer. Os IDs customizados entram como atributos dos spans existentes.
6. Novas intenções exigem contexto versão 1 completo. Linhas criadas antes desse contexto ficam com as colunas nulas e inelegíveis para publicação automática, aguardando reconciliação explícita. O serviço não inventa IDs para elas.

## Consequências

- Logs do relay e headers AMQP mantêm a correlação com a requisição que originou o job.
- O span de publicação pode chegar muito depois do encerramento do trace original, inclusive em outro dia. Backends de APM podem já ter fechado ou descartado esse trace, ou exibi-lo de forma fragmentada. A continuação é tentada pelo contexto W3C; retenção e exibição dependem do backend e não são prometidas.
- Com amostrador baseado no pai, a flag de amostragem gravada no `traceparent` pode prevalecer sobre a configuração vigente no momento da publicação.
- Contexto inválido em linha existente não deve ser corrigido silenciosamente; a linha fica para reconciliação.
- Na data original desta ADR, o worker aceitava `correlationId` somente como UUID e não modelava `journalId`/`sessionId`. Essa limitação foi superada no consumidor local: os três headers são propagados e validados na jornada integrada; veja [logs](../logging.md).

## Alternativas consideradas

| Alternativa | Motivo para não adotar |
|---|---|
| Publicar sem contexto | Perde correlação entre solicitação, publicação e execução |
| Persistir `requestId` | Faria tentativas diferentes compartilharem a identidade de uma execução |
| Persistir `baggage` completa | Pode carregar dados arbitrários ou sensíveis para o banco |
| Gerar IDs ausentes nas linhas antigas | Criaria rastreabilidade falsa |

Referência: [W3C Trace Context](https://www.w3.org/TR/trace-context/).
