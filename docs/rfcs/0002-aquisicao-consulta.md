# RFC 0002 — Aquisição e consulta interna de execução

> Atualização em 21/12/2026: esta RFC preserva o recorte e as evidências da entrega original. As observações de ausência de consumidor, HTTP, ACK, recuperação e execução dos testes foram superadas pelas [RFC 0004](0004-recuperacao-desfechos-http.md) e [evidências atuais](../arquitetura.md#evidências-e-limites). Pendências de disponibilidade de ZIP e HML continuam abertas.

- Estado: implementação interna validada localmente; configuração desabilitada por padrão. Contrato HTTP continua proposto.
- Data: 09/12/2026.
- Decisões: [ADR 0001](../adrs/0001-postgresql-metadados.md), [ADR 0002](../adrs/0002-publicacao-outbox.md), [ADR 0004](../adrs/0004-aquisicao-execucao.md).
- Contratos: [coordenação](../contracts/extraction-coordination.md), [persistência](../database.md), [logs](../logging.md).

A [RFC 0003](0003-ciclo-execucao.md) estende este incremento com renovação e registros internos de conclusão/falha. As tabelas de escopo abaixo descrevem o recorte original de aquisição/consulta.

## Escopo

| Neste incremento | Fora deste incremento |
|---|---|
| Casos de uso internos `AcquireExtraction` e `LookupExtraction` | Endpoints, controller, representação `Problem`, OpenAPI alterado |
| Reserva de execução com lease e idempotência por chave | Renovação, conclusão, falha, recuperação e nova tentativa (D8) |
| Migração V3 e adapter PostgreSQL | Cliente HTTP, consumidor Go, ACK de consumo (D7) |
| Fábrica de referência de destino do ZIP | Upload, SDK S3, verificação de existência ou bytes |
| Observabilidade da coordenação | Autenticação interna, autorização por operação |
| Configuração automática condicionada e desligada | Kubernetes, KEDA, implantação |

Nada neste incremento expõe rota ou é chamado por outro serviço. A funcionalidade está disponível somente como casos de uso internos montados pela configuração.

## Entrada

`AcquisitionRequest(jobId, acquisitionKey, executorId)` valida os três campos como strings opacas não brancas (`isNotBlank`), sem trim nem normalização. Nenhum deles precisa ser UUID.

`executorId` deve ser fornecido por uma fronteira interna confiável. No futuro adapter HTTP, ele será derivado da identidade do chamador autenticado, depois de verificar o acesso e antes de consultar estado. Não vem do body, de headers de rastreabilidade (`x-correlation-id`, `x-journal-id`, `x-session-id`, `traceparent`) nem funciona como credencial. Como a autenticação interna continua pendente, nenhum chamador externo pode fornecer esse valor hoje.

`LookupExtraction.lookup(jobId)` valida o `jobId` da mesma forma.

## Aquisição

`AcquireExtraction.acquire` abre a sessão bloqueada do job pela porta `ExecutionCoordinationStore.withJob` e decide conforme a ordem do [ADR 0004](../adrs/0004-aquisicao-execucao.md):

| Situação | Resultado | Efeito |
|---|---|---|
| Job inexistente | `Rejected(JOB_NOT_FOUND)`, código `job_not_found` | Nenhum |
| Job sem reserva | `Assigned(job, reservation)` | Gera `attemptId` UUID, destino e lease; grava reserva e ponteiro |
| Mesma chave, mesmo executor, reserva corrente vigente | `Assigned` com a reserva persistida | Nenhum; mesmo ID, destino e `leaseExpiresAt`, sem renovar |
| Mesma chave, outro executor | `Rejected(ACQUISITION_OWNER_MISMATCH)`, código `forbidden` | Nenhum; nenhum dado da reserva é devolvido |
| Mesma chave, reserva não corrente ou expirada | `Rejected(ATTEMPT_OBSOLETE)`, código `attempt_obsolete` | Nenhum; a chave não é reciclada |
| Outra chave, reserva corrente vigente | `Rejected(ATTEMPT_UNAVAILABLE)`, código `attempt_unavailable` | Nenhum |
| Outra chave, reserva corrente expirada | `Rejected(JOB_NOT_ELIGIBLE)`, código `job_not_eligible` | Nenhum; não cria retry (D8) |

Rejeições esperadas são resultados selados, não exceções. O caso de uso só devolve o resultado depois que a transação é confirmada. Exceções reais (falha de banco, commit incerto, transação ambiente) propagam e não devem ser interpretadas como rejeição.

`Assigned` carrega o `ExtractionJob` lido do banco (vídeo, opções e trechos), a origem do vídeo registrada, o destino e o prazo. Job e opções são imutáveis pelas portas atuais, que só criam registros. Origem e destino ficam gravados na reserva no momento da aquisição.

### Lease e relógio

`created_at` e `lease_expires_at` são calculados com `clock_timestamp()` lido depois do `FOR UPDATE OF job`. A reserva está vigente enquanto `instanteObservado < leaseExpiresAt`; no instante exato do prazo ela já é expirada. O relógio do worker e da JVM não participam.

### Destino

`ConfiguredArchiveDestinationFactory` cria somente uma `ObjectReference` com bucket configurado e chave `prefixo + attemptId + ".zip"`, sem versão. Não interpola `jobId` ou outros IDs opacos recebidos, não faz upload e não usa SDK de storage. O domínio (`ExecutionReservation`) e o banco rejeitam destino igual à origem em bucket e chave, mesmo com versões diferentes. A unicidade de `(bucket, key)` do destino impede reutilização entre tentativas.

## Consulta

`LookupExtraction` usa `ExecutionCoordinationStore.snapshot`, uma única instrução SQL que lê o ponteiro, a reserva corrente e `clock_timestamp()`, sem lock e sem mutação.

| Situação | Resultado |
|---|---|
| Job inexistente | `NotFound` |
| Sem reserva corrente | `Unassigned` |
| Reserva corrente expirada | `Unassigned` |
| Reserva corrente vigente | `Active(attemptId, leaseExpiresAt)` |

`Active` não contém origem, destino nem executor e não transfere a execução. `Unassigned` não promete elegibilidade: um job com reserva expirada também é `Unassigned` e continua recusando nova aquisição com `job_not_eligible`. `completed` não é retornado por este recorte, pois a persistência do resultado não existe.

## Transações

- A aquisição abre e confirma uma transação própria pelo `DatabaseExecutor`. Se houver transação ambiente ativa, a operação falha antes de abrir conexão.
- Nenhuma chamada de rede ocorre durante a transação.
- A sessão `LockedExtraction` só pode ser usada na mesma thread e transação; é invalidada em `finally`. Usos posteriores falham.
- A consulta usa transação somente leitura curta, também rejeitando transação ambiente.

## Configuração

`ExecutionCoordinationConfiguration` é uma auto-configuração registrada depois de `PostgresPersistenceConfiguration`. Ela só é ativada com `DatabaseExecutor` disponível e `framoryx.coordination.enabled=true`.

| Propriedade | Default | Regra |
|---|---|---|
| `framoryx.coordination.enabled` | `false` | Liga a montagem dos casos de uso |
| `framoryx.coordination.lease-duration` | Nenhum | Obrigatória quando habilitada; positiva, exata em milissegundos e representável em milissegundos `int64` |
| `framoryx.coordination.archive-bucket` | Nenhum | Obrigatória quando habilitada; não branca |
| `framoryx.coordination.archive-key-prefix` | Vazio | Opcional; prefixo técnico da chave do ZIP |

Não há default de duração nem de bucket: o código não escolhe prazo nem bucket de produção. A validação de duração não garante que `created_at + duração` caiba no intervalo de `timestamptz` do PostgreSQL. Valores extremos podem passar na configuração e falhar na aquisição, com rollback; não foi adotado limite de produto. A duração real de cada ambiente precisa ser definida antes da habilitação.

Nenhum arquivo de configuração versionado habilita a coordenação neste incremento; o runtime atual permanece com ela desligada e sem HTTP.

## Observabilidade

`ObservedCoordination` implementa `CoordinationObserver`, chamado explicitamente pelos casos de uso.

| Sinal | Conteúdo |
|---|---|
| Span | `coordination.acquire` ou `coordination.lookup`, atributo `jobId` e `coordination.outcome`; os IDs de rastreabilidade são acrescentados pelo processor já existente |
| Evento `coordination.completed` (INFO) | `event.outcome` (`assigned`, `active`, `unassigned`, `not_found`, `rejected`), `coordination.operation`, `jobId`, `attemptId` quando aplicável, `coordination.code` somente em rejeição, `duration_ms` |
| Evento `coordination.failed` (ERROR) | Exceção real, com causa; o span é marcado com erro |
| Timer `framoryx.app.coordination.operation` | Labels `operation` (`acquire`, `lookup`) e `outcome` (os cinco acima e `error`) |

Rejeições esperadas não geram ERROR. Na aquisição, job inexistente é `rejected` com código `job_not_found`; na consulta é `not_found`. O timer conta operações, inclusive reenvios idempotentes; não representa jobs únicos nem extrações concluídas. Métricas não têm IDs, chave de aquisição, origem, destino nem credenciais como labels. As operações de banco continuam pelo `IntegrationExecutor`, com `context.jobId`, sem registrar a chave de aquisição nem referências de objetos. A validação de domínio (campos não brancos) ocorre antes da observação. Restrições de representação do PostgreSQL, como NUL e surrogate inválido, são verificadas pelo adapter dentro da operação observada e geram erro de persistência/operação, não uma rejeição de aquisição tipada. Esse comportamento deve ser mapeado na futura fronteira HTTP antes de divulgar entradas externas.

## Verificação

Esta evidência corresponde ao incremento V3, anterior à V4. A validação do ciclo atual está registrada separadamente na [RFC 0003](0003-ciclo-execucao.md#verificação).

Validação local em 09/12/2026: `./gradlew test postgresIntegrationTest rabbitmqIntegrationTest ciCoverageVerification bootJar --offline --no-daemon` aprovado, com 183 testes comuns, 44 de PostgreSQL e 6 de RabbitMQ (233 no total), sem falhas ou testes ignorados. Cobertura combinada de linhas: 97,74% (1.038 de 1.062). Após reforçar o vínculo da sessão à sincronização da transação de origem, `./gradlew postgresIntegrationTest ciCoverageVerification bootJar --offline --no-daemon` passou novamente, incluindo rejeição de uso em `REQUIRES_NEW` e retomada da sessão original. As suítes comum e RabbitMQ mantêm as evidências da execução completa anterior, sem alterações nesses componentes. Os containers usam bancos e broker temporários; nenhum ambiente Kubernetes foi executado.

Também passaram `scripts/ci/check-contracts.py` (cinco operações, 65 exemplos e schema AMQP), os 10 testes auxiliares em `tests/ci` e `git diff --check`. Isso não comprova execução desta revisão na CI remota, contrato HTTP implementado ou integração com o worker.

Os testes de coordenação verificam os cenários abaixo.

| Cenário | Resultado esperado |
|---|---|
| Aquisições concorrentes com chaves distintas | Uma `Assigned`; demais `attempt_unavailable` |
| Aquisições concorrentes com a mesma chave e executor | Mesma atribuição para todas |
| Mesma chave, outro executor | `forbidden`, sem dados |
| Repetição antes do prazo | Mesmo `attemptId`, destino e `leaseExpiresAt` |
| Repetição no instante exato do prazo ou depois | `attempt_obsolete` |
| Chave nova após expiração | `job_not_eligible`; nenhuma reserva nova |
| Job inexistente | `job_not_found` na aquisição, `NotFound` na consulta |
| Relógio lido após o lock | Instante posterior à espera pelo bloqueio |
| Falha durante a gravação | Rollback de reserva e ponteiro |
| Commit visível por conexão independente com `autoCommit=false` | Reserva e ponteiro visíveis após retorno |
| Transação ambiente e uso da sessão fora da transação | Rejeitados |
| Chave estrangeira composta e unicidades | Ponteiro para reserva de outro job, chave duplicada e destino duplicado rejeitados |
| Linhas existentes antes da V3 | Preservadas com ponteiro nulo; nenhuma tentativa inventada |
| Configuração | Desligada por padrão; habilitada exige duração e bucket válidos |
| Observabilidade | Spans, eventos e timer com os campos e labels acima |

## Pendências

- Contrato HTTP, autenticação interna e derivação de `executorId` do chamador.
- Renovação e sua cadência, conclusão, falha e persistência do resultado (`completed`).
- Recuperação após expiração, nova tentativa, máximo de tentativas (D8).
- Retenção das reservas e das chaves de aquisição.
- ACK de consumo (D7) e geração da chave no consumidor Go.
- Validação de evidências do storage antes do aceite.
- Duração de lease e bucket de cada ambiente.

Referências: [PostgreSQL, cláusula de bloqueio](https://www.postgresql.org/docs/current/sql-select.html#SQL-FOR-UPDATE-SHARE), [PostgreSQL, bloqueios de linha](https://www.postgresql.org/docs/current/explicit-locking.html#LOCKING-ROWS) e [PostgreSQL, `clock_timestamp()`](https://www.postgresql.org/docs/current/functions-datetime.html#FUNCTIONS-DATETIME-CURRENT).
