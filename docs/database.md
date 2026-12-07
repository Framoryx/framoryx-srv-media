# Persistência PostgreSQL

PostgreSQL é o único banco principal do serviço de mídia. Vídeos e ZIPs permanecem no storage; o serviço guarda referências e metadados. Este incremento registra vídeos e solicitações de extração com suas intenções de despacho. O caso de uso interno e o relay estão descritos na [RFC 0001](rfcs/0001-solicitacao-outbox.md). Não implementa endpoints de negócio, aquisição/lease de tentativa nem aceite do ZIP oficial.

## Modelo e fronteiras

| Tabela | Responsabilidade |
|---|---|
| `media_videos` | Metadados do original, proprietário, referência e retenção |
| `extraction_jobs` | Vídeo, solicitante, opções e instante da solicitação |
| `extraction_segments` | Trechos com posição explícita e durações exatas |
| `extraction_dispatch_intents` | Identidade estável de mensagem, contexto durável, agendamento, reserva técnica e confirmação do envio |

`VideoStore` cadastra e consulta um vídeo independentemente de extrações. `ExtractionRegistrationStore.register(job, dispatch, context)` insere job, todos os trechos e intenção com contexto obrigatório na mesma transação. O vídeo precisa existir; vários jobs podem referenciar o mesmo vídeo. Solicitante e proprietário do original não precisam ser iguais. A consulta do job e de seus trechos compartilha uma transação somente leitura e uma única conexão, inclusive quando o pool possui capacidade de uma conexão. Os IDs são fornecidos pelo chamador; o adapter não cria identidades nem consulta um relógio global. O instante da intenção deriva do instante da solicitação.

Há chaves estrangeiras e restrições de unicidade para identidades. Inserções duplicadas falham sem sobrescrever registros; conflito de intenção reverte também o job e seus trechos. Nenhuma publicação RabbitMQ ocorre dentro dessa transação. Falhas de transação são reportadas pelo contrato de persistência; uma falha de commit pode ter resultado incerto e requer reconciliação pelos IDs antes de repetir. O cadastro não repete gravações automaticamente. O relay reagenda falhas tipadas do publisher com a mesma identidade de mensagem. Este cadastro não implementa idempotência HTTP nem significa que o worker executou o processamento. A relação entre mensagem e tentativa de execução segue o contrato de coordenação, sem derivar posse do `message_id`.

O domínio permanece Kotlin puro. Os adapters usam `JdbcClient` e `TransactionTemplate`, com SQL explícito e mapeamento separado. A configuração de persistência é habilitada depois do JDBC, quando há `JdbcClient` disponível; os testes comuns que excluem `DataSourceAutoConfiguration` continuam sem exigir banco. O starter JPA existente foi preservado, mas não há entidades ORM neste incremento; geração automática de DDL e open-in-view ficam desativados.

## Representação dos dados

Instantes e durações do domínio são armazenados como segundos e nanossegundos normalizados, sem conversão a `double`, `timestamp` ou `interval`. Prazos técnicos do relay usam `timestamptz` e cálculo de intervalo em milissegundos pelo relógio do banco; não representam durações de vídeo. Isso preserva a precisão e durações que não cabem em `Long` quando convertidas para nanossegundos. `expiresAt` continua derivado do domínio. Enums usam códigos textuais explícitos; a ordem dos trechos é reconstruída por posição. Os construtores do domínio validam novamente os dados lidos.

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

As operações de persistência passam pelo executor central de integrações: logs estruturados e spans recebem o contexto de rastreabilidade ativo. IDs, parâmetros SQL, credenciais e texto de consultas não são labels de métricas. Não há novo logger em cada adapter. A V2 persiste somente `correlationId`, `journalId`, `sessionId` e W3C opcional, nunca `requestId` nem baggage arbitrária. Linhas da V1 sem contexto ficam inelegíveis e aguardam reconciliação explícita. Claim e transições usam uma instrução SQL em transações curtas explícitas, confirmadas mesmo quando o pool desativa autocommit, sem conexão/transação retida durante o broker; chamadas sob transação ambiente são rejeitadas. Veja [ADR 0002](adrs/0002-publicacao-outbox.md) e [ADR 0003](adrs/0003-contexto-duravel.md).

O indicador de saúde do datasource participa do health agregado. As probes liveness/readiness preservam suas regras atuais; readiness não passa automaticamente a depender de todos os serviços externos. A exposição Actuator permanece limitada aos endpoints já definidos e não adiciona autenticação ou regras de acesso de produto.

## Verificação

```sh
./gradlew postgresIntegrationTest
./gradlew qualityCheck bootJar
```

`postgresIntegrationTest` usa PostgreSQL 18 em container oficial `postgres:18-alpine`, banco temporário e credenciais aleatórias de teste, sem usar a base da aplicação. A versão alvo do servidor implantado continua a definir. Os testes verificam migração/reaplicação, representação exata, múltiplos jobs por vídeo, conflito concorrente, rollback e leitura de commit por conexão independente. Também consultam métricas HTTP/Prometheus mantendo uma conexão real emprestada e identificam o produto do driver como PostgreSQL.

A CI tem um job PostgreSQL próprio e exige sua evidência JaCoCo junto das suítes comum e RabbitMQ. A tarefa comum `test` continua sem Docker. A validação local não equivale a execução desta versão do workflow no GitHub ou ingestão em Grafana/APM remoto.

Referências: [métricas de datasource no Spring Boot](https://docs.spring.io/spring-boot/reference/actuator/metrics.html) e [datasources SQL](https://docs.spring.io/spring-boot/reference/data/sql.html).
