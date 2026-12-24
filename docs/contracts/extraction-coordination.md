# Contrato de coordenação de extrações — provedor Spring

Estado: contrato HTTP em proposta revisável, versão `0.2.0-draft`, 20/12/2026 (revisão anterior `0.1.1-draft`, 30/11/2026); rotas preservadas e schema estendido com `kind: failed` em acquire e lookup. Recuperação após lease expirado, ACK somente após desfecho durável e rotas de desfecho opt-in estão na [ADR 0007](../adrs/0007-recuperacao-ack-duravel.md) e na [RFC 0004](../rfcs/0004-recuperacao-desfechos-http.md); os testes PostgreSQL reais e a jornada técnica com o worker passaram no host e no kind, conforme [evidências](../arquitetura.md#evidências-e-limites). Aquisição e consulta existem como casos de uso internos validados localmente, desligados por padrão, com rotas opt-in ([RFC 0002](../rfcs/0002-aquisicao-consulta.md), [ADR 0004](../adrs/0004-aquisicao-execucao.md)); veja [Implementação interna](#implementação-interna-de-aquisição-e-consulta). Este documento formaliza, na contraparte Spring, a proposta de coordenação elaborada no repositório do worker. Renovação, conclusão e falha também existem como casos de uso internos ([RFC 0003](../rfcs/0003-ciclo-execucao.md)). Acquire, lookup e renew podem ser expostos por HTTP com TLS mútuo, em configuração opt-in ([ADR 0006](../adrs/0006-coordenacao-mtls.md)); complete e fail exigem a flag adicional `framoryx.coordination.http.outcomes-enabled`. O aceite de metadados não implementa disponibilidade, `ZipArchive` nem publicação de resultado. Cadastro, outbox e reservas de execução estão descritos em [persistência PostgreSQL](../database.md). A [especificação OpenAPI 3.1.1](extraction-coordination.openapi.yaml) descreve a representação; este documento descreve garantias transacionais, de concorrência e de idempotência que um schema não demonstra, além do estado de implementação e das decisões pendentes.

A base é a proposta `0.1.0-draft` do worker (`docs/contracts/extraction-coordination.*` e RFC 0001 em `docs/rfcs/0001-extraction-execution.md` do repositório `Framoryx/framoryx-worker-extract`), também em revisão. Operações, rotas e campos foram preservados. Esta revisão descreve os cabeçalhos atuais do serviço, remove `x-request-id` do contrato de entrada e deixa o requestId local na resposta. A consulta sem efeitos não retorna conflito de tentativa (`409`); seus estados são resumidos na resposta 200. Estas clarificações diferenciam a revisão do draft de origem. Veja [Rastreabilidade](#rastreabilidade).

O serviço de mídia é a fonte de verdade de metadados, jobs, tentativas, resultados e relógio. O worker lê o original, produz e envia o ZIP pelas suas portas e solicita ao serviço o aceite do resultado; ele não escreve no banco do serviço. Não há transação distribuída entre banco, armazenamento e broker.

## Inventário e estado de implementação

| Informação | Worker Go | Serviço de mídia Spring |
| --- | --- | --- |
| Repositório | `Framoryx/framoryx-worker-extract` | `framoryx-srv-media` (este repositório) |
| Stack | Go | Kotlin, Spring Boot 4.2, Java 25 |
| Papel | Orquestrar processamento e manipular bytes por portas | Autoridade de vídeos, jobs, tentativas, resultados e ZIPs |
| Persistência de negócio | Sem escrita no banco do serviço | PostgreSQL/Flyway para cadastro de vídeo, job/trechos, intenção de despacho (V1/V2) e reservas de execução com lease (V3, validada localmente); V4 registra resultado único por job e falha por tentativa; renovação interna disponível, sem disponibilidade física ou efeitos de publicação |
| Mensageria | Consumidor ainda não implementado | Publisher AMQP e relay da outbox implementados ([contrato v1](extraction-requested-v1.md), [ADR 0002](../adrs/0002-publicacao-outbox.md)); relay automático desabilitado por padrão |
| Coordenação | Cliente HTTP das cinco operações e cliente mTLS, ainda não ligados ao runtime | Cinco casos de uso, desligados por padrão; acquire, lookup e renew por HTTP opt-in; complete e fail por flag adicional; recuperação opt-in |
| Domínio | Modos, trechos e resultado validados | `ExtractionJob`, `ExtractionAttempt`, `ExecutionReservation`, `ExtractionResult`, `ZipArchive` e objetos de valor; com registros internos `ExecutionCompletion` e `ExecutionFailure` |
| Autenticação interna | Cliente mTLS com CA do serviço e certificado do worker | TLS mútuo obrigatório; `executorId` = única URI SAN do certificado, autorizada por lista explícita |

A jornada técnica entre as duas implementações foi validada; isso não transforma a revisão draft em contrato de API pública nem comprova armazenamento S3 ou disponibilidade de download.

## Implementação interna de aquisição e consulta

Esta seção descreve os casos de uso internos consumidos pelas rotas HTTP opt-in. O restante do documento continua sendo o contrato proposto. Detalhes em [RFC 0002](../rfcs/0002-aquisicao-consulta.md) e [ADR 0004](../adrs/0004-aquisicao-execucao.md).

| Contrato proposto | Implementação interna atual |
| --- | --- |
| `acquire` com `jobId` e `acquisitionKey` no body | `AcquisitionRequest(jobId, acquisitionKey, executorId)`, strings opacas não brancas sem trim; `executorId` vem de fronteira interna confiável, nunca do body ou de headers de rastreabilidade |
| Vínculo com o chamador autenticado | Reserva vinculada a `executorId`; mesma chave com outro executor devolve `forbidden` sem dados. O futuro adapter deve derivar `executorId` do chamador autenticado, verificando acesso antes de consultar estado |
| Ordem de decisão 1 (resultado aceito → `completed`) | Implementada internamente; devolve o resultado e instante persistidos |
| Ordem de decisão 2 a 5 | Implementadas sob `FOR UPDATE OF job`, com relógio `clock_timestamp()` lido após o lock |
| Passo 2 após renovação concorrente | A repetição devolve o `leaseExpiresAt` persistido, sem extensão implícita; `RenewExtraction` renova explicitamente |
| Passo 5, job elegível | Job sem reserva. Reserva corrente expirada sem desfecho: `job_not_eligible` sem recuperação; com recuperação, nova tentativa até o máximo configurado e, depois, `failed` com `attempts_exhausted` (D8, [ADR 0007](../adrs/0007-recuperacao-ack-duravel.md)) |
| Falha da tentativa corrente | `failed` em acquire (qualquer chave do mesmo executor ou chave nova) e em lookup; antes da ADR 0007 era `attempt_obsolete`/`job_not_eligible` e `Unassigned` |
| `lookup` com `unassigned`, `active`, `completed`, `failed` | `NotFound`, `Unassigned` (inclusive reserva expirada), `Active(attemptId, leaseExpiresAt)`, `Completed` com resultado e instante persistidos, `Failed` somente para a tentativa corrente |
| Destino exclusivo | Chave `prefixo + attemptId + ".zip"` no bucket configurado; unicidade de bucket/chave e destino diferente da origem, mesmo com versões diferentes |
| Erros `Problem` e códigos HTTP | Resultados selados com códigos estáveis (`job_not_found`, `forbidden`, `attempt_obsolete`, `attempt_unavailable`, `job_not_eligible`); tradução HTTP pendente |

A configuração `framoryx.coordination.enabled` é `false` por padrão. Habilitá-la exige `lease-duration` e `archive-bucket` explícitos; o código não define default para nenhum deles. Mesmo habilitada, nenhuma rota é registrada.

### Extensão interna: renovação, conclusão e falha

`RenewExtraction`, `CompleteExtraction` e `FailExtraction` usam a mesma transação bloqueada, com identidade operacional, fencing e lease pelo relógio PostgreSQL. Conclusão/falha idênticas já registradas são reconhecidas após vencimento, sem alterar instante; conteúdo diferente recebe conflito. Renovação não reativa tentativa encerrada. A V4 impõe um desfecho por tentativa e uma conclusão por job. Detalhes e limites no [ADR 0005](../adrs/0005-desfechos-execucao.md).

O registro de conclusão é somente aceite interno de metadados. Não cria `ZipArchive`, disponibilidade de download, notificações ou intenções de publicação de resultado, nem verifica existência dos bytes. Com `framoryx.coordination.http.outcomes-enabled=true`, o 200 de `complete` expõe esse aceite técnico; ele é desfecho durável suficiente para o ACK de consumo (D7), mas não disponibilidade do ZIP. Os passos de disponibilidade e intenções de efeitos descritos em [Conclusão](#conclusão-duplicatas-e-concorrência) continuam pendentes.

## Exposição HTTP com TLS mútuo

Decisão registrada no [ADR 0006](../adrs/0006-coordenacao-mtls.md). Com `framoryx.coordination.http.enabled=true`, o serviço registra `POST` para `acquire`, `lookup` e `renew`. `complete` e `fail` respondem `404`, a menos que `framoryx.coordination.http.outcomes-enabled=true` também esteja configurado (default `false`); nesse caso usam a mesma identidade, autorização, validação de body e limite de tamanho, testados em `CoordinationOutcomesMutualTlsTest`.

| Etapa | Comportamento |
| --- | --- |
| Inicialização | Exige casos de uso de coordenação (PostgreSQL), lista `framoryx.coordination.http.executors` não vazia de URIs absolutas e distintas, e `server.ssl` com identidade do servidor e `client-auth=need`; caso contrário a aplicação não sobe |
| Handshake | Sem certificado de cliente ou com certificado de CA não confiável, a conexão falha antes de qualquer resposta HTTP |
| Identidade | `executorId` é a única URI SAN do certificado folha. Nenhum header, body ou ID de rastreabilidade participa |
| Autorização | URI ausente, múltipla ou fora da lista resulta em `403 forbidden`, antes de ler o body ou consultar estado |
| Body | Exige `Content-Type: application/json` e no máximo 64 KiB; fora disso, `400 invalid_request` |
| Resposta | Mesmos `Problem`, códigos e representações das operações internas, com `Cache-Control: no-store` |

O operador fornece CA, certificado do servidor e lista de executores; nenhum certificado, domínio ou URI é fixado no código. O TLS mútuo vale para todo o listener HTTP do serviço; separar portas para APIs públicas ou Actuator continua pendente. A prova é local: handshake real com certificados efêmeros no teste `CoordinationMutualTlsTest`. Não há teste ponta a ponta com o cliente Go.

## Pré-condição de proteção

O transporte e a identidade do chamador usam TLS mútuo (`securitySchemes.workerCertificate`, tipo `mutualTLS`). A autorização é uma lista explícita de executores, igual para todas as operações expostas; permissões por operação não foram definidas. Proteção das referências de armazenamento continua pendente.

Toda chamada deve ter identidade e autorização verificadas antes de consultar ou divulgar estado, inclusive em respostas idempotentes. Reconhecer um aceite antes de checar o lease não dispensa essa proteção. `complete` e `fail` só são registrados com a flag de desfechos, separada e desligada por padrão.

## Operações

Payloads usam `application/json`; erros usam `application/problem+json`; respostas usam `Cache-Control: no-store`. IDs ficam no body, sem assumir formato adequado a segmento de URL. A consulta usa POST somente para transportar essa identidade e continua sem efeitos. Schemas e exemplos estão nos `components` do OpenAPI.

| Operação | Rota POST | Resposta 200 | Efeito permitido | 409 aplicáveis |
| --- | --- | --- | --- | --- |
| Adquirir | `/internal/v1/extraction-coordination/acquire` | `active` com job/destino/lease, `completed` ou `failed` | Criar atomicamente uma tentativa se elegível, inclusive recuperação opt-in; reconhecer aquisição, conclusão ou falha anterior | `job_not_eligible`, `attempt_unavailable`, `attempt_obsolete` |
| Consultar | `/internal/v1/extraction-coordination/lookup` | `unassigned`, resumo `active`, `completed` ou `failed` | Somente leitura | Não se aplica |
| Renovar | `/internal/v1/extraction-coordination/renew` | Resumo `active` com prazo vigente | Estender somente a autorização atual e válida | `attempt_obsolete` |
| Concluir | `/internal/v1/extraction-coordination/complete` | `completed` com resultado e instante duráveis | Aceitar resultado ou reconhecer repetição idêntica | `result_conflict`, `attempt_obsolete` |
| Informar falha | `/internal/v1/extraction-coordination/fail` | Falha e `recordedAt` duráveis, sem `kind` | Encerrar a tentativa válida ou reconhecer repetição idêntica | `failure_conflict`, `attempt_obsolete` |

`400`, `401`, `403`, `404`, `500` e `503` são comuns a todas as operações, conforme a tabela de [erros](#erros-e-resultado-incerto).

Consulta não autoriza execução. `unassigned` significa ausência de tentativa ativa e de resultado aceito; não promete elegibilidade, retry ou estado final do produto. O resumo `active` não contém origem/destino e não transfere autorização a outro executor. Reserva expirada nunca é apresentada como ativa, mesmo antes de existir substituta.

## Aquisição e idempotência

`(jobId, acquisitionKey)` identifica uma chamada lógica de aquisição. O worker mantém a chave nas repetições dessa chamada, inclusive após perder a resposta HTTP. Execuções independentes, inclusive entregas duplicadas do broker em outro executor, usam chaves próprias. A chave não deve ser derivada do job, do `message_id` AMQP ou do `requestId`: o consumidor gera um UUID aleatório por entrega do broker e o mantém em memória nas repetições dessa entrega (D7/D8, [ADR 0007](../adrs/0007-recuperacao-ack-duravel.md)). O serviço vincula a aquisição ao chamador autenticado; a chave não é credencial, token de lease ou permissão.

Na mesma transação, após validar o acesso do chamador e o executor vinculado à chave de aquisição existente, o serviço verifica em ordem:

1. Resultado aceito para o job: devolver `completed`, sem criar tentativa.
2. Mesma aquisição aceita, com tentativa vigente e válida: devolver a mesma tentativa, origem, opções e destino, com o `leaseExpiresAt` atual lido do serviço, sem renovar. Após renovação concorrente, devolver o prazo renovado, nunca um snapshot antigo.
3. Aquisição dessa chave expirada, encerrada ou substituída sem conclusão: `409 attempt_obsolete`; a chave não é reciclada.
4. Outra aquisição com tentativa ativa: `409 attempt_unavailable`.
5. Job não elegível: `409 job_not_eligible`. Elegível: atribuir tentativa e destino exclusivo e persistir antes de responder.

Implementação atual: falha registrada na tentativa corrente é verificada logo após o passo 1 e devolve `failed`. Com recuperação habilitada, reserva corrente expirada sem desfecho torna o job elegível para uma chave nova até o máximo configurado (que inclui a primeira tentativa); ao atingi-lo, o serviço grava `attempts_exhausted` e devolve `failed`. A ordem completa está na [RFC 0004](../rfcs/0004-recuperacao-desfechos-http.md#ordem-de-decisão-do-acquire).

Consultas e reenvios não criam tentativas implicitamente. Um executor reiniciado sem a chave antiga consulta, aguarda ou depende de recuperação autorizada pelo serviço; não reconstrói a aquisição a partir de logs. O horizonte de retenção dos registros de idempotência deve ser compatível com a recuperação do job; nenhum TTL numérico é definido aqui.

## Lease e fencing

`leaseExpiresAt` é atribuído pelo serviço. Toda transição nova exige tentativa vigente e `agoraDoServiço < leaseExpiresAt`, verificados na transação que grava a transição. O relógio do worker não autoriza operações. O `attemptId` vigente funciona como fencing: transições de tentativas expiradas, encerradas ou substituídas são rejeitadas no serviço mesmo que o processo antigo continue executando.

Renovar não reduz o prazo, não cria tentativa e não reativa reserva expirada, encerrada ou substituída. O worker não escolhe duração. Repetições de renovação podem devolver prazos diferentes; não há idempotência temporal. Resposta perdida não prova extensão: o worker consulta e reconcilia antes de continuar.

Duração do lease, frequência de renovação, margem de segurança, timeouts de rede e retries permanecem pendentes; nenhum timestamp de exemplo define default. Lease não é ACK, heartbeat nem extensão do timeout de entrega do broker. O ACK ocorre somente após desfecho durável (D7); a duração do lease precisa ser compatível com o `consumer_timeout`/delivery timeout do broker de cada ambiente, o que ainda não está configurado.

## Conclusão, duplicatas e concorrência

`complete` recebe o `ExtractionResult` completo, que representa um único ZIP por job com todos os trechos. O serviço compara valores semânticos: identidades, referência, contagem, tamanho e duração. Ordem de campos, espaços de serialização e cabeçalhos não alteram a comparação. `versionId` ausente e vazio são equivalentes; versão não vazia é comparada literalmente. Strings de negócio não são aparadas nem normalizadas.

A transação de conclusão deve:

1. Reconhecer primeiro resultado idêntico já aceito para a tentativa e devolver o mesmo `completedAt`, inclusive após expiração, sem repetir disponibilidade, notificações ou intenções de publicação.
2. Rejeitar resultado diferente para tentativa já aceita com `409 result_conflict`.
3. Para novo aceite, exigir tentativa vigente, autorização e lease válido; tentativa antiga recebe `409 attempt_obsolete`.
4. Validar vídeo, job, tentativa, medidas e destino contra a atribuição persistida, sem confiar apenas nos campos recebidos.
5. Persistir resultado, transições, instante de disponibilidade e intenções duráveis de efeitos na mesma transação e responder 200 somente após o commit.

A implementação garante um resultado oficial por job e serializar aquisição, renovação, conclusão e falha concorrentes com garantias do PostgreSQL (bloqueio por job e restrições de unicidade descritos no ADR 0005). Resultados iguais concorrentes convergem ao mesmo aceite; conteúdos diferentes nunca são ambos aceitos. Nenhuma transação permanece aberta durante o processamento do vídeo. Para a aquisição, a serialização por `FOR UPDATE OF job` e as tabelas estão no [ADR 0004](../adrs/0004-aquisicao-execucao.md); a outbox está no [ADR 0002](../adrs/0002-publicacao-outbox.md). A estratégia interna para renovação, conclusão e falha está no [ADR 0005](../adrs/0005-desfechos-execucao.md); efeitos de disponibilidade/publicação continuam pendentes.

O ZIP precisa de frames e tamanho positivos; `processingDurationNs=0` é válido. Origem e destino não podem coincidir em bucket e chave, mesmo com versões diferentes. O arquivo confirmado usa bucket/chave do destino autorizado e, quando a versão do destino foi fixada e não é vazia, a mesma versão. Referência e medidas recebidas não provam existência ou integridade física: a validação de evidências do armazenamento precisa ser definida antes do aceite real.

Upload concluído, presença do objeto, confirmação de publicação no broker e ACK de consumo não equivalem ao aceite do serviço. Somente o 200 de `complete` (ou o `completed` devolvido por `acquire`/`lookup`) representa conclusão. Se a resposta se perder, consultar ou repetir o mesmo resultado resolve a ambiguidade; não se inicia outra extração automaticamente. Reconstruir `ExtractionResult` apenas pela chave/tamanho do ZIP não é prometido.

## Registro de falha

O worker informa `jobId`, `attemptId`, código e mensagem técnica. O serviço decide o estado oficial. Desde a [ADR 0007](../adrs/0007-recuperacao-ack-duravel.md), falha explícita é terminal para o job: não inicia retry nem publica nova mensagem, e acquire/lookup a devolvem como `kind: failed`. A resposta de `fail` mantém o formato sem `kind`. Esgotamento de tentativas é registrado pelo próprio serviço com o código `attempts_exhausted`, por caminho dedicado que exige reserva expirada sem desfecho.

Falha idêntica já aceita é reconhecida antes de exigir lease, preservando `recordedAt` e efeitos. Conteúdo diferente recebe `409 failure_conflict`. Nova falha exige tentativa vigente e válida e nunca substitui conclusão aceita; erro de limpeza após conclusão é diagnóstico, não falha da tentativa. Verificar lease, registrar falha, encerrar autorização e registrar intenções duráveis ocorrem na mesma transação. Na corrida entre nova conclusão e nova falha apenas um desfecho é aceito; o outro recebe `attempt_obsolete`. Renovação concorrente não reativa tentativa encerrada. Cancelamento de job não faz parte deste contrato.

## Erros e resultado incerto

| HTTP | Código | Tratamento |
| --- | --- | --- |
| 400 | `invalid_request` | JSON, representação ou regra de domínio inválida; sem aceitação parcial |
| 401/403 | `unauthenticated` / `forbidden` | Identidade técnica por certificado mTLS e URI SAN autorizada |
| 404 | `job_not_found` | Estado indisponível; não prova ausência de efeitos anteriores |
| 409 | `job_not_eligible` / `attempt_unavailable` | Aquisição recusada; não executar |
| 409 | `attempt_obsolete` | Aquisição/tentativa expirada, encerrada ou substituída |
| 409 | `result_conflict` / `failure_conflict` | Reenvio diferente do já aceito; não sobrescrever |
| 500/503 | `internal_error` / `coordination_unavailable` | Estado potencialmente incerto; consultar/reconciliar sem presumir rollback |

Os erros seguem [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457.html) com `code` como extensão estável, `type=about:blank` e textos em português. A decisão do cliente usa status e `code`, nunca `detail`. Não devolver credenciais, tokens, stack traces ou IDs de rastreabilidade no corpo. Timeout ou conexão interrompida não provam ausência de commit.

O `GlobalExceptionHandler` atual responde com `ApiExceptionResponse` (`status`, `timestamp`, `message`, `path`, `subErrors`), sem `code` e sem `application/problem+json`. Ele não implementa estes endpoints e não foi alterado. As rotas funcionais de coordenação usam `CoordinationProblem` dedicado para produzir `application/problem+json`, sem alterar a resposta do handler MVC geral.

## Representação e limites do schema

IDs, buckets e chaves são strings opacas não brancas; espaços válidos são preservados. O pattern `\S` do OpenAPI é verificação inicial e não define sozinho a semântica. O domínio Spring usa `isNotBlank` do Kotlin/JDK, o worker usa `strings.TrimSpace` e o [schema AMQP v1](extraction-requested-v1.schema.json) usa conjunto explícito de espaços Kotlin/JDK. O alinhamento entre esses conjuntos permanece pendente; este contrato não altera o pattern da proposta.

Inteiros usam `integer`/`int64` até `9223372036854775807`; campos `Ns` são nanossegundos inteiros. O adapter Spring deve decodificar em `Long` e converter com `Duration.ofNanos`, rejeitando decimais, strings numéricas e valores fora da faixa, sem passar por `double` ou milissegundos. Consumidores JavaScript precisam de parsing de inteiros grandes; os exemplos usam `9007199254740993` para evidenciar perda de precisão.

O schema valida campos, tipos, enums, faixas, ao menos um trecho e intervalo positivo em `sampling`/zero em `all_frames`. O serviço ainda verifica `endNs > startNs`, ordem cronológica, ausência de sobreposição, identidades relacionadas, destino e precedência transacional; trechos adjacentes são válidos. Não há default de formato, intervalo ou modo. Campos desconhecidos devem ser rejeitados: o adapter precisa configurar e testar explicitamente essa rejeição e a ausência de coerções numéricas, sem depender dos defaults do Jackson ou do Spring Boot.

## Correspondência com o domínio atual

| Contrato | Domínio Spring atual | Lacuna |
| --- | --- | --- |
| `ExtractionJob.jobId`, `options` | `ExtractionJob.id`, `ExtractionJob.options` | `attemptId` e `source` vêm de `ExtractionAttempt` e `Video`; mapeamento explícito no adapter |
| `ExtractionJob.attemptId` | `ExtractionAttempt.id`, dentro de `ExecutionReservation.attempt` | `ExecutionReservation` guarda `acquisitionKey`, `executorId`, origem, destino e `leaseExpiresAt`; com registros internos `ExecutionCompletion` e `ExecutionFailure` |
| `VideoSource` | `Video.id`, `Video.source` | — |
| `ObjectReference` | `ObjectReference(bucket, key, versionId?)` | Equivalência de `versionId` vazio e nulo precisa ser tratada na comparação |
| `mode`, `imageFormat` | `ExtractionMode`, `ImageFormat` | Mapeamento explícito `sampling`/`all_frames` e `png`/`jpeg` |
| `startNs`, `endNs`, `frameIntervalNs` | `VideoSegment.start/end`, `ExtractionOptions.frameInterval` (`Duration`) | O construtor tem default `Duration.ZERO`; o adapter deve exigir o campo explícito |
| `ExtractionResult` | `ExtractionResult` (`processingDuration` em `Duration`) | — |
| `completedAt` | `ExecutionCompletion.completedAt` | Instante do aceite técnico; distinto de disponibilidade do ZIP |
| `destination`, `leaseExpiresAt` | `ExecutionReservation.destination`, `ExecutionReservation.leaseExpiresAt` | Mapeamento implementado em `CoordinationResponse` |
| `FailureReport`, `recordedAt` | `FailureReport` e `ExecutionFailure` | Falha terminal do job, sem retry automático; `attempts_exhausted` gerado pelo serviço |

`ZipArchive.create` já verifica que tentativa, resultado, job e vídeo pertencem ao mesmo job. `ExecutionReservation` verifica destino diferente da origem em bucket e chave. A conclusão interna verifica o destino autorizado e persiste o resultado; evidências físicas e efeitos de disponibilidade/publicação continuam pendentes.

## Relação com o contrato AMQP v1

O [contrato AMQP v1](extraction-requested-v1.md) já implementado publica `{schemaVersion, jobId}` com `message_id` estável fornecido pelo chamador. A mensagem avisa que um job existe; não atribui tentativa, lease ou destino. O worker obtém esses dados somente por `acquire`.

Confirmação positiva do broker significa aceite da publicação sem return observado. Ela não indica consumo, aquisição, processamento ou conclusão. O ACK de consumo pelo worker ocorre somente após desfecho durável (`completed` ou `failed`), conforme D7 na [ADR 0007](../adrs/0007-recuperacao-ack-duravel.md); ele não substitui `complete`, e `attempt_obsolete` não o autoriza. A implementação está ligada ao runtime Go no perfil local.

O contrato AMQP e este contrato exigem que a chave de aquisição distinga execuções independentes. Como redeliveries preservam o `message_id`, usar somente esse valor faria executores distintos compartilharem a mesma autorização. A identidade estável da mensagem é correlação de despacho, não credencial nem chave suficiente de posse.

## Rastreabilidade

Comportamento atual do filtro HTTP deste serviço, que os endpoints herdarão:

| Cabeçalho | Entrada | Resposta |
| --- | --- | --- |
| `traceparent` / `tracestate` | Propagação W3C nativa da instrumentação | Devolução não exigida |
| `x-correlation-id`, `x-journal-id`, `x-session-id` | Valor único, não branco e sem caracteres de controle é preservado como string opaca; caso contrário, UUID gerado | Valor efetivo |
| `x-request-id` | Fora do contrato de entrada; se recebido, ignorado. O serviço gera `requestId` local por requisição | `requestId` local (UUID) |

Os IDs ficam no MDC e são incluídos pelo Logback; não aparecem no corpo de erro. Nenhum deles participa de idempotência ou autorização, e o contexto recebido não é credencial; a identidade do executor vem exclusivamente do certificado autorizado.

Diferenças com a proposta do worker, sem decisão tomada: o worker trata `x-correlation-id` como UUID v4 e substitui valores inválidos, enquanto o serviço aceita strings opacas; o worker gera `x-request-id` por chamada, enquanto o serviço não adota o valor recebido; `x-journal-id` e `x-session-id` existem somente no serviço. O OpenAPI descreve os cabeçalhos como `string` sem formato forçado. Unificar formatos exige decisão explícita.

## Cenários de aceite para a implementação

| Cenário | Resultado exigido |
| --- | --- |
| Duas aquisições concorrentes com chaves distintas | Uma tentativa ativa; outra `attempt_unavailable` |
| Repetição da mesma aquisição após resposta perdida | Mesma atribuição e prazo vigente sem extensão; após expiração, `attempt_obsolete` |
| Repetição de aquisição após renovação concorrente | Mesma identidade e prazo renovado lido do serviço |
| Consulta | Nenhuma criação, renovação ou transferência de execução |
| Renovação tardia ou de tentativa substituída | Rejeição; prazo nunca reativado ou reduzido |
| Conclusão idêntica duplicada após expiração | Mesmo resultado e `completedAt`, sem efeitos duplicados |
| Conclusão diferente ou de tentativa antiga | `result_conflict`/`attempt_obsolete`; um único resultado oficial |
| Falha duplicada e erro de limpeza após conclusão | Falha idêntica reconhecida; sucesso não rebaixado |
| Corrida entre nova conclusão e nova falha | Um desfecho aceito; outro `attempt_obsolete` |
| Queda entre upload, commit e resposta | Reconciliação sem inferir execução exatamente uma vez |
| Inteiros acima de `2^53` e próximos de `MaxInt64` | Preservados e comparados exatamente |
| Campos desconhecidos, decimais e strings numéricas | `400 invalid_request` |
| Chamada sem identidade comprovada | `401`/`403` antes de qualquer divulgação de estado |
| Nova entrega após lease expirado, recuperação ligada | Uma única nova tentativa sob concorrência; chave antiga `attempt_obsolete`; worker antigo não renova, conclui nem falha |
| Máximo de tentativas atingido | `attempts_exhausted` gravado uma vez e devolvido como `failed` nas repetições |
| Falha explícita ou conclusão aceita | Nunca recuperadas; `failed`/`completed` para qualquer nova entrega |

Os cenários de aquisição e consulta sem HTTP foram verificados localmente conforme a [RFC 0002](../rfcs/0002-aquisicao-consulta.md#verificação); as transições internas e a V4 estão descritas na [RFC 0003](../rfcs/0003-ciclo-execucao.md). Recuperação e rotas de desfecho estão na [RFC 0004](../rfcs/0004-recuperacao-desfechos-http.md); os testes PostgreSQL reais e a jornada técnica com o worker no kind passaram conforme [evidências atuais](../arquitetura.md#evidências-e-limites). Efeitos de disponibilidade/publicação e a jornada pública continuam pendentes. Validar o OpenAPI e seus exemplos comprova consistência de representação. Concorrência, durabilidade, autorização, lease e recuperação exigem testes contra a implementação e o banco escolhidos.

## Decisões pendentes

- Autorização por operação além da lista de executores, rotação/revogação de certificados e separação de listeners.
- Integração dos efeitos de disponibilidade e publicação com os desfechos internos; serialização pelo job e unicidade da V4 definidas no [ADR 0005](../adrs/0005-desfechos-execucao.md).
- Duração de lease e máximo de tentativas por ambiente, cadência de renovação, timeouts, relação com o timeout de entrega do broker e retenção de reservas e chaves de aquisição.
- Classificação de falhas. Recuperação após lease expirado e máximo configurável foram decididos (D8, [ADR 0007](../adrs/0007-recuperacao-ack-duravel.md)).
- Implementação no consumidor do ACK após desfecho durável (D7, decidido) e da `acquisitionKey` aleatória por entrega.
- Formato aceito de IDs de rastreabilidade e conjunto de espaços para identificadores entre Go e Kotlin.
- Representação `Problem` no handler do serviço.
- Validação de evidências do armazenamento antes do aceite e equivalência entre `completedAt` e disponibilidade.

Referências: [OpenAPI 3.1.1](https://spec.openapis.org/oas/v3.1.1.html), [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457.html) e [RFC 8259, interoperabilidade numérica](https://www.rfc-editor.org/rfc/rfc8259.html#section-6).
