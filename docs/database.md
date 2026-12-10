# Persistência PostgreSQL

PostgreSQL é o único banco principal do serviço de mídia. Vídeos e ZIPs permanecem no storage; o serviço guarda referências e metadados. O banco registra vídeos e solicitações de extração com suas intenções de despacho ([RFC 0001](rfcs/0001-solicitacao-outbox.md)) e reservas de execução com lease para aquisição e consulta internas ([RFC 0002](rfcs/0002-aquisicao-consulta.md)). A V4 acrescenta renovação e desfechos internos ([RFC 0003](rfcs/0003-ciclo-execucao.md)); não implementa endpoints de negócio nem verifica bytes ou disponibiliza ZIPs para download.

## Modelo e fronteiras

| Tabela | Responsabilidade |
|---|---|
| `media_videos` | Metadados do original, proprietário, referência e retenção |
| `extraction_jobs` | Vídeo, solicitante, opções e instante da solicitação |
| `extraction_segments` | Trechos com posição explícita e durações exatas |
| `extraction_dispatch_intents` | Identidade estável de mensagem, contexto durável, agendamento, reserva técnica e confirmação do envio |
| `execution_outcomes` | Desfecho por tentativa: conclusão ou falha; uma conclusão por job, sem efeitos automáticos de disponibilidade |
| `execution_reservations` | Aquisições aceitas: tentativa, chave de aquisição, executor, origem e destino gravados, criação e fim do lease |

`VideoStore` cadastra e consulta um vídeo independentemente de extrações. `ExtractionRegistrationStore.register(job, dispatch, context)` insere job, todos os trechos e intenção com contexto obrigatório na mesma transação. O vídeo precisa existir; vários jobs podem referenciar o mesmo vídeo. Solicitante e proprietário do original não precisam ser iguais. A consulta do job e de seus trechos compartilha uma transação somente leitura e uma única conexão, inclusive quando o pool possui capacidade de uma conexão. Os IDs são fornecidos pelo chamador; o adapter não cria identidades nem consulta um relógio global. O instante da intenção deriva do instante da solicitação.

Há chaves estrangeiras e restrições de unicidade para identidades. Inserções duplicadas falham sem sobrescrever registros; conflito de intenção reverte também o job e seus trechos. Nenhuma publicação RabbitMQ ocorre dentro dessa transação. Falhas de transação são reportadas pelo contrato de persistência; uma falha de commit pode ter resultado incerto e requer reconciliação pelos IDs antes de repetir. O cadastro não repete gravações automaticamente. O relay reagenda falhas tipadas do publisher com a mesma identidade de mensagem. Este cadastro não implementa idempotência HTTP nem significa que o worker executou o processamento. A relação entre mensagem e tentativa de execução segue o contrato de coordenação, sem derivar posse do `message_id`.

O domínio permanece Kotlin puro. Os adapters usam `JdbcClient` e `TransactionTemplate`, com SQL explícito e mapeamento separado. A configuração de persistência é habilitada depois do JDBC, quando há `JdbcClient` disponível; os testes comuns que excluem `DataSourceAutoConfiguration` continuam sem exigir banco. O starter JPA existente foi preservado, mas não há entidades ORM neste incremento; geração automática de DDL e open-in-view ficam desativados.

## Representação dos dados

Instantes e durações do domínio são armazenados como segundos e nanossegundos normalizados, sem conversão a `double`, `timestamp` ou `interval`. Prazos técnicos do relay e das reservas de execução usam `timestamptz`, com precisão de microssegundos, e duração exata em milissegundos aplicada sobre o relógio do banco; não representam durações de vídeo. Isso preserva a precisão e durações que não cabem em `Long` quando convertidas para nanossegundos. `expiresAt` continua derivado do domínio. Enums usam códigos textuais explícitos; a ordem dos trechos é reconstruída por posição. Os construtores do domínio validam novamente os dados lidos.

IDs, bucket, chave e versão usam `text`, preservando espaços, Unicode e `versionId` nulo ou vazio. O driver é configurado com `logServerErrorDetail=false` para não incluir valores das linhas nos detalhes de erros registrados. O adapter rejeita NUL e sequências UTF-16 que não possam ser convertidas corretamente para UTF-8. Permanecem os limites técnicos do PostgreSQL, inclusive tamanho de valores e entradas em índices: a escolha de `text` não promete strings ilimitadas e não cria um novo limite de produto. O `message_id` respeita o limite técnico AMQP de 255 bytes UTF-8 antes da escrita.

Ainda não existe um caso concreto de metadados flexíveis que exija `JSONB`; nenhuma coluna genérica foi criada antecipadamente. As regras centrais permanecem em campos e relações explícitos. Dados antigos que deixem de atender a futuras regras de domínio precisarão de estratégia de migração própria, não normalização silenciosa na leitura.

## Configuração e migrações

`configs/database.yaml` é importado pela aplicação:

| Variável | Default | Uso |
|---|---|---|
| `DATABASE_URL` | `jdbc:postgresql://localhost:5432/framoryx` | URL JDBC |
| `DATABASE_USERNAME` | `framoryx` | Principal de conexão |
| `DATABASE_PASSWORD` | Vazio | Segredo fornecido pelo ambiente; nenhum segredo real é versionado |
| `DATABASE_POOL_MAX_SIZE` | `10` | Máximo de conexões Hikari |
| `DATABASE_POOL_MIN_IDLE` | `2` | Mínimo ocioso do pool |
| `DATABASE_CONNECTION_TIMEOUT_MS` | `30000` | Espera máxima para obter conexão |

As migrações Flyway ficam em `db/migration`. `V1__create_media_registration.sql` cria as quatro tabelas e seus índices. Flyway aplica e valida as migrações na inicialização; `clean` está desabilitado. Não há criação automática do banco/usuário, provisionamento AWS ou implantação nesta entrega. O ambiente precisa disponibilizar o banco e permissões apropriadas para a estratégia de migração adotada.

A `V2__enable_extraction_outbox.sql` acrescenta contexto versionado, agendamento, token/lease, `delivery_attempts`, confirmação e última falha. Um índice parcial atende intenções elegíveis. Linhas da V1 sem contexto permanecem preservadas e inelegíveis até reconciliação explícita; nenhuma identidade é gerada retroativamente. Os checks mantêm pares token/lease consistentes e impedem estado publicado com reserva ou última falha pendente.

A `V3__create_execution_reservations.sql` cria `execution_reservations` e acrescenta `extraction_jobs.current_attempt_id`. V1 e V2 permanecem imutáveis. Colunas de job, trechos e instantes de domínio em segundos/nanossegundos não mudam.

| Restrição | Garantia |
|---|---|
| `PRIMARY KEY (id)` | `attemptId` único |
| `FOREIGN KEY (job_id)` | Reserva pertence a job existente |
| `UNIQUE (job_id, acquisition_key)` | Uma reserva por chave lógica de aquisição em cada job |
| `UNIQUE (job_id, id)` | Alvo da chave estrangeira composta do ponteiro |
| `UNIQUE (destination_bucket, destination_key)` | Destino exclusivo, independentemente da versão |
| `CHECK (lease_expires_at > created_at)` | Prazo posterior à criação |
| `CHECK` origem diferente do destino | Bucket ou chave diferentes, mesmo com versões diferentes |
| `FOREIGN KEY (id, current_attempt_id)` em `extraction_jobs` | Ponteiro só aponta reserva do próprio job |

Origem e destino ficam gravados na reserva, com `versionId` opcional. `created_at` e `lease_expires_at` são instantes técnicos calculados pelo relógio do banco. Linhas existentes antes da V3 ficam com `current_attempt_id` nulo; nenhuma tentativa é criada retroativamente.

### Aquisição e consulta

`PostgresExecutionCoordinationStore.withJob` abre transação de escrita própria e bloqueia somente a linha do job com `SELECT ... FOR UPDATE OF job`, juntando o vídeo para obter a origem. Depois do lock lê `clock_timestamp()`; `now()` não é usado porque reflete o início da transação. A sessão `PostgresLockedExtraction` consulta reservas pela chave ou pelo ponteiro, insere a reserva e atualiza o ponteiro somente se ainda for nulo. Ela só funciona na thread e transação de origem e é invalidada ao final. O commit ocorre antes de o caso de uso devolver o resultado.

`snapshot` lê ponteiro, reserva corrente e `clock_timestamp()` numa única instrução, em transação somente leitura, sem lock e sem mutação. As duas operações rejeitam transação ambiente e não fazem chamadas de rede dentro da transação. Regras de decisão em [ADR 0004](adrs/0004-aquisicao-execucao.md).

Job e opções não são alterados pelas portas atuais, que só criam registros. Isso não garante imutabilidade dos bytes ou existência dos objetos no storage, que continua sem adapter. Liberar o ponteiro ou permitir nova tentativa após expiração depende de política própria (D8); nenhum procedimento SQL manual é recomendado como recuperação.

## Métricas e saúde

O Actuator e o Micrometer instrumentam o `DataSource` e o Hikari automaticamente. O pool tem nome estável `framoryx-media`. A configuração existente oferece JSON em `/actuator/metrics/{nome}` e formato Prometheus em `/actuator/prometheus`, além da exportação OTLP previamente configurada.

| Família | O que mede |
|---|---|
| `jdbc.connections.active`, `.idle`, `.max`, `.min` | Uso e limites das conexões do datasource |
| `hikaricp.connections.active`, `.idle`, `.pending`, `.max`, `.min` | Uso, espera e limites do pool |
| `hikaricp.connections.acquire` | Tempo para obter conexão do pool |
| `hikaricp.connections.usage` | Tempo durante o qual uma conexão fica emprestada |
| `hikaricp.connections.creation` | Tempo de criação de conexões |
| `hikaricp.connections.timeout` | Quantidade de timeouts na obtenção de conexão |

```sh
curl http://localhost:8080/actuator/metrics/jdbc.connections.active
curl http://localhost:8080/actuator/metrics/hikaricp.connections.pending
curl 'http://localhost:8080/actuator/metrics/hikaricp.connections.acquire?tag=pool:framoryx-media'
curl http://localhost:8080/actuator/prometheus
```

Essas são métricas da aplicação e do pool conectado ao PostgreSQL. Elas não representam tempo de execução de cada SQL, locks, tamanho do banco, replicação ou todas as estatísticas internas do servidor. Métricas internas do PostgreSQL dependem de coleta específica futura. Tempo para adquirir conexão não deve ser interpretado como tempo de consulta.

As operações de persistência passam pelo executor central de integrações: logs estruturados e spans recebem o contexto de rastreabilidade ativo. IDs, parâmetros SQL, credenciais e texto de consultas não são labels de métricas. Não há novo logger em cada adapter. A V2 persiste somente `correlationId`, `journalId`, `sessionId` e W3C opcional, nunca `requestId` nem baggage arbitrária. Linhas da V1 sem contexto ficam inelegíveis e aguardam reconciliação explícita. Claim e transições usam uma instrução SQL em transações curtas explícitas, confirmadas mesmo quando o pool desativa autocommit, sem conexão/transação retida durante o broker; chamadas sob transação ambiente são rejeitadas. Veja [ADR 0002](adrs/0002-publicacao-outbox.md) e [ADR 0003](adrs/0003-contexto-duravel.md). As operações de aquisição e consulta registram `context.jobId`, sem chave de aquisição nem referências de objetos; o evento e o timer da coordenação estão na [RFC 0002](rfcs/0002-aquisicao-consulta.md#observabilidade).

O indicador de saúde do datasource participa do health agregado. As probes liveness/readiness preservam suas regras atuais; readiness não passa automaticamente a depender de todos os serviços externos. A exposição Actuator permanece limitada aos endpoints já definidos e não adiciona autenticação ou regras de acesso de produto.

## Verificação

```sh
./gradlew postgresIntegrationTest
./gradlew qualityCheck bootJar
```

`postgresIntegrationTest` usa PostgreSQL 18 em container oficial `postgres:18-alpine`, banco temporário e credenciais aleatórias de teste, sem usar a base da aplicação. A versão alvo do servidor implantado continua a definir. Os testes verificam migração/reaplicação, representação exata, múltiplos jobs por vídeo, conflito concorrente, rollback e leitura de commit por conexão independente. Também consultam métricas HTTP/Prometheus mantendo uma conexão real emprestada e identificam o produto do driver como PostgreSQL. O incremento anterior V3, em 09/12/2026, aprovou 44 testes PostgreSQL, incluindo V3, aquisição concorrente, idempotência, relógio após bloqueio, isolamento da sessão e commit; os resultados históricos estão na [RFC 0002](rfcs/0002-aquisicao-consulta.md#verificação). A revisão V4 tem 12 testes PostgreSQL adicionais compilados e ainda não executados por falta de margem de disco; a validação e a cobertura combinada atuais estão pendentes conforme a [RFC 0003](rfcs/0003-ciclo-execucao.md#verificação).

A CI tem um job PostgreSQL próprio e exige sua evidência JaCoCo junto das suítes comum e RabbitMQ. A tarefa comum `test` continua sem Docker. A validação local não equivale a execução desta versão do workflow no GitHub ou ingestão em Grafana/APM remoto.

Referências: [métricas de datasource no Spring Boot](https://docs.spring.io/spring-boot/reference/actuator/metrics.html) e [datasources SQL](https://docs.spring.io/spring-boot/reference/data/sql.html).

## Desfechos de execução — V4

`V4__record_execution_outcomes.sql` cria a tabela `execution_outcomes`. A chave primária `attempt_id` impede conclusão e falha simultâneas da mesma tentativa; a chave estrangeira `(job_id, attempt_id)` impede misturar identidades. Um índice único parcial em `job_id` para `kind = 'completed'` garante resultado único. Checks exigem campos exclusivos de resultado ou falha, medidas positivas e duração não negativa em segundos/nanossegundos exatos.

As transições usam a mesma sessão bloqueada, com verificação de lease vigente e desfecho ausente. Renovação nunca reduz o prazo. Conclusão e falha não sobrescrevem registros; o caso de uso reconhece duplicatas idênticas e devolve o instante já gravado. O snapshot consulta conclusão aceita independentemente do ponteiro corrente e não apresenta falha como autorização ativa. Migrações V1, V2 e V3 permanecem inalteradas; a V4 não inventa desfechos para registros anteriores.

O código/mensagem de falha é persistido para diagnóstico e não enviado aos logs como payload. Esses registros não equivalem a classificação definitiva, recuperação ou disponibilidade física do ZIP. Veja [ADR 0005](adrs/0005-desfechos-execucao.md).
