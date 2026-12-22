# RFC 0001 — Solicitação interna de extração e relay da outbox

> Atualização em 21/12/2026: esta RFC preserva o recorte e as evidências da entrega original. As observações de ausência de consumidor, HTTP, ACK, recuperação e execução dos testes foram superadas pelas [RFC 0004](0004-recuperacao-desfechos-http.md) e [evidências atuais](../arquitetura.md#evidências-e-limites). Pendências de disponibilidade de ZIP e HML continuam abertas.

- Estado: implementada no fluxo interno; consumidor e coordenação de execução continuam pendentes.
- Data: 06/12/2026.
- Decisões: [ADR 0001](../adrs/0001-postgresql-metadados.md), [ADR 0002](../adrs/0002-publicacao-outbox.md), [ADR 0003](../adrs/0003-contexto-duravel.md).
- Contratos: [AMQP v1](../contracts/extraction-requested-v1.md), [coordenação](../contracts/extraction-coordination.md), [persistência](../database.md), [logs](../logging.md).

## Escopo

| Neste incremento | Fora deste incremento |
|---|---|
| Caso de uso interno de solicitação de extração | Endpoints de negócio e autenticação |
| Contexto durável na intenção de despacho | Consumidor do worker e momento do ACK de consumo |
| Relay da outbox com claim, lease técnico de publicação e fencing | Coordenação HTTP, tentativas e lease de execução |
| Registro do resultado do confirm e reagendamento | Resultado oficial, disponibilidade do ZIP |
| Evento de log terminal e métricas do relay | Máximo de tentativas, DLQ, classificação de falhas permanentes |

O relay automático fica desabilitado por padrão até existirem consumidor idempotente e coordenação. Habilitá-lo antes disso publica mensagens que ninguém consome com as garantias exigidas.

## Solicitação

`SubmitExtraction` recebe um `ExtractionJob` e um `ExtractionDispatch` já validados. Primeiro verifica o vínculo entre eles e consulta o vídeo; ausência encerra a operação sem gravar nada. Captura então o contexto corrente por uma porta e grava job, trechos e intenção de despacho com contexto versão 1 numa transação de escrita. A chave estrangeira mantém o vínculo com o vídeo mesmo sob concorrência. Não chama o broker.

O contexto versão 1 exige `correlationId`, `journalId` e `sessionId`, com `traceparent` e `tracestate` opcionais ([ADR 0003](../adrs/0003-contexto-duravel.md)). `requestId` não é gravado. IDs de job e de mensagem continuam fornecidos pelo chamador; o caso de uso não gera identidades nem cria regras de idempotência HTTP.

Falha de commit tem resultado incerto. Quem chamou deve reconciliar pelos IDs de job e mensagem antes de repetir, como já descrito em [persistência](../database.md).

## Modelo da intenção

A migração V1 é imutável. Uma migração V2 acrescenta a `extraction_dispatch_intents`:

| Grupo | Conteúdo |
|---|---|
| Contexto | Versão do contexto, `correlation_id`, `journal_id`, `session_id`, `traceparent`, `tracestate` |
| Agendamento | Instante a partir do qual a linha pode ser publicada |
| Claim | Token UUID e fim do lease técnico de publicação, sempre juntos ou ambos nulos |
| Resultado | Contagem de tentativas de entrega, instante de publicação e última falha (`NOT_SENT`, `UNROUTABLE`, `REJECTED`, `UNKNOWN`) |

As colunas de contexto são anuláveis para preservar linhas criadas pela V1. Uma restrição exige que o contexto esteja todo nulo ou que seja versão 1 completo, com `tracestate` somente quando houver `traceparent`. Linhas sem contexto ficam fora do índice parcial de elegibilidade e não são publicadas automaticamente. Elas aguardam reconciliação explícita, sem IDs inventados.

## Ciclo do relay

Cada tick reivindica no máximo uma intenção. Reivindicar um lote deixaria linhas aguardando em fila local enquanto seus leases expiram, aumentando as publicações duplicadas.

1. **Claim.** Uma instrução SQL em transação curta explícita, com CTE, `FOR UPDATE SKIP LOCKED` e `UPDATE ... RETURNING`. Elegível: contexto versão 1, não publicada, instante de agendamento já alcançado e sem lease vigente. Ordem: agendamento, criação e `message_id`. O token é um UUID novo; o lease é calculado com o relógio do banco. A contagem `delivery_attempts` avança no claim, incluindo tentativas que terminem antes do envio. O adapter rejeita transações ambiente para evitar publicação com claim ainda não confirmado.
2. **Contexto.** Fora da transação: IDs no MDC, `requestId` novo, span Micrometer com pai no W3C gravado ou novo trace raiz.
3. **Publicação.** Chamada ao publisher existente, que espera o confirm até o timeout configurado. Sem transação aberta e sem retry interno.
4. **Resultado.** Uma instrução SQL em transação curta explícita que atualiza a linha somente se o token for o mesmo e o lease ainda estiver vigente pelo relógio do banco.

Esboço ilustrativo do claim (a consulta real fica no adapter de persistência):

```sql
WITH candidate AS (
    SELECT message_id
    FROM extraction_dispatch_intents
    WHERE context_version = 1
      AND published_at IS NULL
      AND available_at <= clock_timestamp()
      AND (lease_until IS NULL OR lease_until <= clock_timestamp())
    ORDER BY available_at, created_at_seconds, created_at_nanos, message_id
    LIMIT 1
    FOR UPDATE SKIP LOCKED
)
UPDATE extraction_dispatch_intents AS intent
SET claim_token = :token,
    lease_until = clock_timestamp() + :lease,
    delivery_attempts = delivery_attempts + 1
FROM candidate
WHERE intent.message_id = candidate.message_id
RETURNING intent.message_id, intent.job_id, intent.context_version,
          intent.correlation_id, intent.journal_id, intent.session_id,
          intent.traceparent, intent.tracestate;
```

### Desfechos

| Resultado do publisher | Atualização cercada pelo token e lease |
|---|---|
| Confirm positivo sem return | Marca publicada e libera o claim |
| `NOT_SENT`, `UNROUTABLE`, `REJECTED`, `UNKNOWN` | Registra a falha, reagenda após o intervalo de retry e libera o claim; a próxima publicação usa o mesmo `message_id` |
| Token diferente ou lease expirado | Nenhuma linha alterada; o relay registra a perda do lease e não sobrescreve o estado |
| Falha no commit da atualização | Resultado incerto, sem inferir perda nem entrega. Se o commit não ocorreu, a linha volta a ser elegível quando o lease expirar; a reconciliação lê o estado da linha |

O confirm não prova que um ZIP ficará disponível, nem que a mensagem foi consumida.

### Duplicatas possíveis

Entrega pelo menos uma vez significa duplicatas aceitas pelo desenho:

- Queda ou falha de commit depois do confirm positivo e antes de marcar a linha como publicada.
- Publicação mais lenta que o lease: outra instância reivindica e publica a mesma mensagem.
- `UNKNOWN` quando o broker aceitou a mensagem.

Todas preservam o `message_id`. RabbitMQ não deduplica por ele. O consumidor do worker precisa ser idempotente e consultar a coordenação; ambos continuam pendentes.

## Configuração

Valores implementados, todos configuráveis. São defaults operacionais, não políticas de produto.

| Variável / propriedade | Default | Regra |
|---|---|---|
| `OUTBOX_RELAY_ENABLED` / `framoryx.outbox.enabled` | Desabilitado | Habilitar somente com consumidor e coordenação prontos |
| `OUTBOX_POLL_INTERVAL` / `framoryx.outbox.poll-interval` | 1 s | Positivo |
| `OUTBOX_CLAIM_DURATION` / `framoryx.outbox.claim-duration` | 30 s | Positivo e maior que o timeout de confirm |
| Timeout de confirm | 10 s | Já existente (`RABBIT_MQ_CONFIRM_TIMEOUT`) |
| `OUTBOX_RETRY_DELAY` / `framoryx.outbox.retry-delay` | 5 s | Positivo |

As três durações da outbox precisam ser positivas e exatas em milissegundos, sem fração de milissegundo, para que o valor aplicado no banco seja o mesmo configurado.

## Observabilidade

- Os eventos genéricos `integration.*` do `IntegrationExecutor` continuam cobrindo banco e broker. O sucesso de claim usa DEBUG para evitar ruído em polling ocioso; falhas continuam ERROR.
- O relay emite `outbox.attempt.completed`, um evento terminal por intenção processada, com `jobId`, `messageId`, resultado e `duration_ms`, além dos IDs do contexto restaurado via MDC.
- O timer `framoryx.app.outbox.attempt` mede quantidade e duração com o único label `outcome`: `published`, `retry_scheduled`, `claim_lost` ou `error`. IDs nunca são labels. Polls vazios não são tentativas.
- O span de publicação pode ser anexado a um trace já encerrado no APM. A exibição depende da retenção do backend ([ADR 0003](../adrs/0003-contexto-duravel.md)).

## Verificação

Validação local em 06/12/2026:

```sh
./gradlew test postgresIntegrationTest rabbitmqIntegrationTest ciCoverageVerification bootJar --no-daemon
```

Resultado: 186 testes JVM aprovados, sem falhas ou skips (150 comuns, 30 com PostgreSQL, 6 de RabbitMQ). A integração PostgreSQL inclui quatro cenários combinados com RabbitMQ real. Cobertura global de linhas: 97,21% (802/825), gate de 80% aprovado e JAR executável gerado. PostgreSQL 18 e RabbitMQ 4.4.1 rodaram em containers temporários. Isso comprova o fluxo interno testado, sem afirmar implantação, restart completo do processo ou processamento pelo worker.

Também passaram os dez testes dos gates de CI e o validador de contratos (cinco operações, 65 exemplos e schema AMQP). A suíte cobre os cenários abaixo e a visibilidade do commit por conexão independente com `autoCommit=false`, além da rejeição de transação ambiente.

| Cenário | Resultado esperado |
|---|---|
| Vídeo inexistente | Nada gravado |
| Falha ao gravar intenção | Job e trechos revertidos |
| Contexto ausente ou incompleto em nova intenção | Rejeitado |
| Duas instâncias concorrentes | Linhas diferentes reivindicadas; nenhuma espera pela outra |
| Linha da V1 sem contexto | Nunca reivindicada automaticamente |
| Confirm positivo | Linha publicada com token e lease vigentes |
| Cada falha tipada | Reagendamento com o mesmo `message_id` |
| Lease expirado antes do resultado | Atualização ignorada; nova instância pode publicar |
| `traceparent` gravado | Span de publicação com o mesmo trace e headers W3C injetados |
| Sem `traceparent` | Novo trace raiz, sem IDs inventados |
| `requestId` | Novo por tentativa; nunca lido do banco |

## Pendências

- Reconciliação das linhas antigas sem contexto: procedimento e responsável.
- Máximo de tentativas, DLQ e classificação de falhas permanentes como `UNROUTABLE` repetido.
- Retenção das intenções publicadas.
- Consumidor idempotente, ACK de consumo (D7) e coordenação de tentativas no worker.
- Alinhamento de `correlationId`, `journalId` e `sessionId` com o worker Go.
- Condição para habilitar o relay automático em ambiente integrado.

Referências: [PostgreSQL, `SKIP LOCKED`](https://www.postgresql.org/docs/current/sql-select.html#SQL-FOR-UPDATE-SHARE), [RabbitMQ, publisher confirms](https://www.rabbitmq.com/docs/confirms#publisher-confirms) e [W3C Trace Context](https://www.w3.org/TR/trace-context/).
