# Framoryx — serviço de mídia

Veja o [mapa de arquitetura e jornadas](docs/arquitetura.md) para componentes, fronteiras de persistência, diagramas e o estado de cada entrega.

## RabbitMQ
 
A configuração Kotlin em `adapter/out/broker/config` define uma topologia de extração com propriedades tipadas. O serviço usa o starter RabbitMQ AMQP 0.9.1 gerenciado pelo Spring Boot. Na versão 4.2, `spring-boot-starter-amqp` passou a atender AMQP 1.0 genérico; `spring-boot-starter-rabbitmq` é o starter correspondente às propriedades `spring.rabbitmq.*` e ao `RabbitTemplate`. Referência: [AMQP no Spring Boot](https://docs.spring.io/spring-boot/reference/messaging/amqp.html).

| Recurso | Default | Variável de ambiente |
|---|---|---|
| Fila durável | `framoryx.extraction.requests` | `RABBIT_MQ_EXTRACTION_QUEUE` |
| Exchange direta durável | `framoryx.extraction` | `RABBIT_MQ_EXTRACTION_EXCHANGE` |
| Routing key | `extraction.requested` | `RABBIT_MQ_EXTRACTION_ROUTING_KEY` |
| Host | `localhost` | `RABBIT_MQ_HOST` |
| Porta | `5672` | `RABBIT_MQ_PORT` |
| Virtual host | `/` | `RABBIT_MQ_VIRTUAL_HOST` |

Credenciais usam `RABBIT_MQ_USERNAME` e `RABBIT_MQ_PASSWORD`; os defaults `guest` são para ambiente local. A topologia usa o prefixo `framoryx.rabbitmq.extraction`; nomes vazios impedem a inicialização. Fila e exchange não são autoexcluídas, e a fila não é exclusiva. O tipo de fila fica a cargo do broker, sem forçar classic/quorum ou definir TTL, DLQ e retentativas.

`RabbitMQConfig` fornece os `Declarables`; o `RabbitAdmin` auto-configurado os declara ao estabelecer conexão com o broker. `ConnectionFactory`, `RabbitTemplate` e `RabbitAdmin` permanecem sob a auto-configuração do Spring Boot. Não existe conexão duplicada ou template manual. Os antigos placeholders `spring.rabbitmq.queueName` e `spring.rabbitmq.exchangename` foram substituídos pelas propriedades da topologia; não é mais necessário fornecê-los para iniciar os testes.

Publisher confirms correlacionados, publisher returns e publicação mandatory estão habilitados. O publisher aguarda e trata confirms/returns; isso não substitui a gravação durável da intenção de despacho ou a idempotência do consumidor. A observação nativa do template e do listener simples está habilitada, usando o tracing existente; o publisher propaga os três IDs customizados nos headers AMQP e conserva o W3C nativo.

O publisher está disponível por porta de saída, sem endpoint de negócio ou consumidor conectado. O despacho durável por outbox está implementado (veja abaixo); o worker local confirma somente após desfecho durável e recupera interrupções até um máximo explícito; mensagens inválidas vão para quarentena. A configuração Amazon MQ de HML continua pendente de execução. Os testes comuns verificam binding/defaults/overrides, topologia e auto-configuração sem broker. A tarefa separada de integração abaixo executa os mesmos componentes contra um RabbitMQ real temporário.

### Publisher de extrações e logs centralizados

A porta `ExtractionDispatcher` recebe `ExtractionDispatch(messageId, jobId)` e é implementada por `RabbitMQExtractionPublisher`. O adapter serializa JSON v1, publica mensagem persistente e aguarda confirms/returns com prazo configurável por `RABBIT_MQ_CONFIRM_TIMEOUT` (default 10s). Não realiza retries automáticos; resultado incerto permanece explícito na exceção. O [contrato de despacho](docs/contracts/extraction-requested-v1.md) detalha o corpo, os headers e as classificações de falha.

`IntegrationExecutor` centraliza span interno, início/fim/falha e duração dos adapters. Os metadados seguros ficam em `context.*`; falhas tipadas têm `exception.code` e IDs de rastreabilidade vêm automaticamente do MDC/Logback. O publisher não contém logger próprio nem registra payload. HTTP interno e AMQP compartilham o helper dos três headers customizados. O W3C continua sob a instrumentação nativa dos clientes.

`SubmitExtraction` verifica a existência do vídeo e registra job, trechos e intenção com contexto durável na mesma transação de escrita. `RelayExtraction` reivindica uma mensagem por vez, publica fora da transação e marca o envio apenas após confirm positivo sem return. Reenvios preservam `messageId`; duplicatas continuam possíveis e exigirão consumidor idempotente. O relay automático fica desabilitado por padrão (`OUTBOX_RELAY_ENABLED=false`).

A [RFC de solicitação e outbox](docs/rfcs/0001-solicitacao-outbox.md) detalha configuração, recuperação, testes e pendências; as [ADRs](docs/adrs/0001-postgresql-metadados.md) registram PostgreSQL, publicação durável e contexto. Não há endpoint público de solicitação; a coordenação só tem rotas internas opt-in protegidas por TLS mútuo.

### Teste de integração com RabbitMQ

Execute `./gradlew rabbitmqIntegrationTest` com um daemon Docker disponível. Para executar todas as verificações: `./gradlew test rabbitmqIntegrationTest check bootJar`.

A tarefa usa Testcontainers na versão gerenciada pelo Spring Boot e a imagem oficial `rabbitmq:4.4.1-management-alpine`, fixada somente como fixture de teste. Não define a versão do broker de produção. O container recebe credenciais temporárias, portas dinâmicas e topologia com nomes únicos; é encerrado ao terminar a classe. Não aponta para o broker da aplicação nem limpa filas externas.

São verificados na tarefa de integração:

- Declaração e re-declaração da fila/exchange duráveis configuradas.
- Publicação na routing key correta, confirm positivo e recebimento dos mesmos bytes.
- Publicação mandatory sem rota, com retorno `312 NO_ROUTE`, mesmo com confirm positivo do broker.
- Publisher de aplicação com JSON v1, identidade estável, headers MDC/W3C e logs JSON reais.
- Republicação possível sem alegar deduplicação pelo broker.

O último caso demonstra que um confirm positivo, isoladamente, não significa entrega à fila. Os payloads são sondas técnicas; não constituem contrato de eventos do worker. Referência da API: [CorrelationData no Spring AMQP](https://docs.spring.io/spring-amqp/api/org/springframework/amqp/rabbit/connection/CorrelationData.html).

A suíte `test`/`check` permanece independente do Docker. A integração precisa ser chamada explicitamente; sem runtime disponível, ela falha, sem converter ausência de infraestrutura em teste aprovado ou ignorado. Os relatórios ficam em `build/reports/tests/rabbitmqIntegrationTest`.

Em Colima, use o socket do perfil desejado apenas na execução. Exemplo para o perfil local `checkout`, depois de iniciado:

```sh
DOCKER_HOST="unix://${HOME}/.colima/checkout/docker.sock" \
TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock \
./gradlew rabbitmqIntegrationTest
```

Isso não troca o contexto Docker padrão. Com Docker Desktop ativo e descoberto automaticamente por Testcontainers, essas variáveis não são necessárias.

## Contratos de coordenação e CI

O [contrato serviço–worker](docs/contracts/extraction-coordination.md) e seu [OpenAPI3.1.1](docs/contracts/extraction-coordination.openapi.yaml) formalizam acquire, lookup, renew, complete e fail. A revisão 0.2.0-draft mantém os IDs no body, int64 exato e idempotência/fencing, e acrescenta `kind: failed` em acquire e lookup. O contrato continua em proposta; acquire, lookup e renew podem ser expostos com TLS mútuo, e complete e fail exigem uma flag adicional.

### Coordenação interna da execução

`AcquireExtraction` e `LookupExtraction` implementam, por casos de uso independentes de transporte, a aquisição idempotente de uma tentativa com lease e a consulta sem efeitos. A implementação foi validada localmente. A aquisição bloqueia a linha do job, lê o relógio do banco depois do lock e grava a reserva em `execution_reservations` (migração V3). Repetir a mesma chave com o mesmo executor durante o lease devolve a mesma atribuição sem renovar; chave obsoleta, outro executor, reserva ativa de outra chave e reserva expirada são rejeitados com códigos estáveis. Expirado o lease sem desfecho, a recuperação opt-in cria nova tentativa para uma chave nova até o máximo configurado e, ao atingi-lo, registra `attempts_exhausted`; desligada, o job permanece inelegível. Falha explícita é terminal. A consulta devolve `NotFound`, `Unassigned`, `Active` com apenas `attemptId` e prazo, `Completed` com o resultado aceito ou `Failed`. Veja [ADR 0007](docs/adrs/0007-recuperacao-ack-duravel.md) e [RFC 0004](docs/rfcs/0004-recuperacao-desfechos-http.md); os testes PostgreSQL reais e a jornada coordenada no kind foram aprovados, conforme as evidências em [arquitetura](docs/arquitetura.md#evidências-e-limites).

| Propriedade | Default | Regra |
|---|---|---|
| `framoryx.coordination.enabled` | `false` | Liga a auto-configuração, que também exige PostgreSQL |
| `framoryx.coordination.lease-duration` | Nenhum | Obrigatória quando habilitada; positiva e exata em milissegundos |
| `framoryx.coordination.archive-bucket` | Nenhum | Obrigatória quando habilitada |
| `framoryx.coordination.archive-key-prefix` | Vazio | Prefixo técnico da chave `prefixo + attemptId + ".zip"` |
| `framoryx.coordination.http.enabled` | `false` | Registra `POST /internal/v1/extraction-coordination/{acquire,lookup,renew}`; exige coordenação habilitada |
| `framoryx.coordination.http.executors` | Nenhum | Obrigatória quando a exposição está ligada; URIs SAN absolutas e distintas dos executores autorizados |
| `framoryx.coordination.http.outcomes-enabled` | `false` | Registra também `complete` e `fail`; exige a exposição HTTP habilitada |
| `framoryx.coordination.recovery.enabled` | `false` | Habilita nova tentativa após lease expirado sem desfecho |
| `framoryx.coordination.recovery.max-attempts` | Nenhum | Obrigatória e positiva quando a recuperação está ligada; inclui a primeira tentativa |

A coordenação fica desligada por padrão; o laboratório integrado habilita-a explicitamente. A fábrica de destino só monta a referência; não há upload, SDK S3 ou FFmpeg, e o serviço não processa bytes de vídeo. O consumidor Go usa este fluxo no perfil local. A recuperação ocorre somente no acquire, sem scheduler; o ACK de consumo deve aguardar desfecho durável (D7). `RenewExtraction`, `CompleteExtraction` e `FailExtraction` complementam os casos de uso internos: renovação monotônica, desfecho único por tentativa e conclusão única por job na migração V4. Duplicatas idênticas preservam o instante original; falhas não disparam retry. O aceite de metadados não cria disponibilidade do ZIP, `ZipArchive`, URL, notificações ou intenções de publicação de resultado, nem atesta o objeto físico. Veja [RFC 0003](docs/rfcs/0003-ciclo-execucao.md) e [ADR 0005](docs/adrs/0005-desfechos-execucao.md). Observabilidade: spans `coordination.acquire`/`coordination.lookup`, eventos `coordination.completed`/`coordination.failed` e timer `framoryx.app.coordination.operation` com labels `operation` e `outcome`. Veja [RFC 0002](docs/rfcs/0002-aquisicao-consulta.md) e [ADR 0004](docs/adrs/0004-aquisicao-execucao.md).

#### Exposição HTTP com TLS mútuo

Com `framoryx.coordination.http.enabled=true`, a aplicação só sobe se `server.ssl` tiver identidade do servidor (`server.ssl.bundle`, `key-store` ou `certificate`) e `server.ssl.client-auth=need`. O `executorId` é a única URI SAN do certificado do cliente e precisa constar na lista de executores; caso contrário a resposta é `403 forbidden`. Sem certificado ou com CA não confiável, o handshake falha. CA, certificados e lista são fornecidos pelo operador; o TLS mútuo vale para todo o listener, inclusive Actuator. Exemplo com bundle SSL:

```yaml
server:
  ssl:
    bundle: coordination
    client-auth: need
spring:
  ssl:
    bundle:
      pem:
        coordination:
          keystore:
            certificate: file:/etc/framoryx/tls/server.crt
            private-key: file:/etc/framoryx/tls/server.key
          truststore:
            certificate: file:/etc/framoryx/tls/worker-ca.crt
framoryx:
  coordination:
    http:
      enabled: true
      executors:
        - spiffe://exemplo.interno/worker/extract
```

Os caminhos e a URI acima são ilustrativos. Detalhes no [ADR 0006](docs/adrs/0006-coordenacao-mtls.md) e no [contrato](docs/contracts/extraction-coordination.md#exposição-http-com-tls-mútuo).

### CI

A [CI do serviço](docs/ci.md) tem 14 jobs separados e descritivos, incluindo testes comuns, integração RabbitMQ, cobertura combinada mínima80%, contratos, build e segurança. Para executar a verificação completa local: `./gradlew qualityCheck bootJar`. A suíte simples continua em `./gradlew test`, sem Docker.

O relatório JaCoCo não exclui classes de produção e reprova se faltar evidência de uma suíte. Trivy bloqueia HIGH/CRITICAL e Gitleaks verifica o histórico. Sonar externo foi preservado; sua aprovação não é simulada por um job interno.

## Actuator e métricas de resiliência

O starter Actuator está habilitado e `configs/management.yaml` expõe somente `health`, `metrics` e `prometheus` por HTTP, com acesso no máximo de leitura. Os endpoints usam a mesma porta da aplicação e o prefixo `/actuator`. Detalhes dos componentes de saúde não são divulgados. Não há autorização específica do Actuator nesta etapa. Quando a coordenação HTTP habilita mTLS, o certificado de cliente é obrigatório também no Actuator; política de rede e eventual listener de gestão separado para HML permanecem a definir.

| Endpoint | Uso |
|---|---|
| `/actuator/health` | Saúde agregada, incluindo indicadores disponíveis, como RabbitMQ |
| `/actuator/health/liveness` | Estado de vida da aplicação |
| `/actuator/health/readiness` | Estado de prontidão da aplicação; não inclui automaticamente todas as dependências externas |
| `/actuator/metrics` | Catálogo das métricas registradas |
| `/actuator/metrics/{nome}` | Diagnóstico JSON de uma métrica, com filtro opcional por tags |
| `/actuator/prometheus` | Coleta no formato Prometheus, utilizável por uma fonte de métricas do Grafana |

Os seis binders Resilience4j já configurados continuam habilitados por padrão. Os nomes nativos incluem `resilience4j.circuitbreaker.calls`, `resilience4j.retry.calls`, `resilience4j.ratelimiter.available.permissions`, `resilience4j.bulkhead.available.concurrent.calls`, `resilience4j.bulkhead.queue.depth` (thread pool) e `resilience4j.timelimiter.calls`. As métricas aparecem quando as instâncias correspondentes são criadas nos registries e refletem suas execuções; configurar apenas `configs.default` não cria uma integração nem gera chamadas. Não há instância fictícia de produção nesta entrega.

```sh
curl http://localhost:8080/actuator/health/readiness
curl http://localhost:8080/actuator/metrics
curl http://localhost:8080/actuator/metrics/resilience4j.circuitbreaker.calls
curl http://localhost:8080/actuator/prometheus
```

As variáveis `CIRCUIT_BREAKER_METRICS_ENABLED`, `RETRY_METRICS_ENABLED`, `RATE_LIMITER_METRICS_ENABLED`, `BULKHEAD_METRICS_ENABLED`, `THREAD_POOL_BULKHEAD_METRICS_ENABLED` e `TIME_LIMITER_METRICS_ENABLED` permitem desativar cada família. O registry OTLP existente foi preservado; Prometheus oferece uma opção adicional de coleta, sem provisionar servidor ou dashboard. Métricas de bibliotecas mantêm seus nomes nativos; o prefixo `framoryx.app` é reservado às métricas customizadas da aplicação. Identificadores de requisição/sessão não são tags de métricas.

Os testes iniciam HTTP real, executam as seis políticas e verificam catálogo, valores de sucesso/falha/retry e saída Prometheus; outro contexto verifica os binders desativados. A indisponibilidade do RabbitMQ não é mascarada na configuração de produção: somente o teste sem broker desativa esse indicador. Exportação OTLP remota continua desabilitada nos testes.

Referências: [endpoints do Spring Boot](https://docs.spring.io/spring-boot/reference/actuator/endpoints.html) e [métricas Resilience4j](https://resilience4j.readme.io/docs/getting-started-3).

## PostgreSQL e métricas do banco

O serviço usa PostgreSQL como único banco principal, com migrações Flyway e adapters SQL separados do domínio. `VideoStore` cadastra o original independentemente; `ExtractionRegistrationStore` grava job, trechos e intenção de despacho na mesma transação, sem publicar no RabbitMQ. A migração V3 acrescenta reservas de execução; a V4 grava os desfechos internos com exclusão de conclusão/falha e resultado único por job. Veja [configuração, garantias e testes](docs/database.md).

A conexão usa `DATABASE_URL`, `DATABASE_USERNAME` e `DATABASE_PASSWORD`. O pool Hikari `framoryx-media` expõe métricas nativas `jdbc.connections.*` e `hikaricp.*` em `/actuator/metrics` e `/actuator/prometheus`. Elas cobrem conexões, espera, aquisição, uso e timeouts do pool; não são estatísticas internas completas do servidor nem medição de cada SQL. Não há IDs ou SQL como labels.

A suíte `./gradlew postgresIntegrationTest` usa PostgreSQL real temporário. O `qualityCheck` combina essa evidência com testes comuns e RabbitMQ, sem excluir classes. Banco, usuários e implantação precisam ser fornecidos pelo ambiente; testes comuns continuam sem banco.

## Domínio de mídia

Os modelos em `domain` são Kotlin puro e usam somente Kotlin/JDK. Não possuem anotações JPA, dependências Spring, campos de rastreabilidade ou leitura de relógio/global. Identidades e instantes são fornecidos pelo chamador; IDs são strings opacas não brancas, sem exigir UUID.

| Package | Conteúdo |
|---|---|
| `domain.entity` | Video, ExtractionJob, ExtractionAttempt, ExecutionReservation, ExecutionCompletion, ExecutionFailure e ZipArchive |
| `domain.valueobject` | ObjectReference, VideoSegment, ExtractionOptions e ExtractionResult |
| `domain.enums` | ImageFormat e ExtractionMode |
| `domain.policy` | RetentionPolicy |
| `domain.validation` | Validações internas compartilhadas |
| `domain.exception` | DomainValidationException |

| Entidade | Responsabilidade |
|---|---|
| `Video` | Proprietário, referência do original, instante de upload concluído/aceito e retenção |
| `ExtractionJob` | Solicitação vinculada a vídeo, solicitante, opções e instante da solicitação |
| `ExtractionAttempt` | Identidade de uma tentativa vinculada ao job |
| `ExecutionCompletion` / `ExecutionFailure` | Registro interno de resultado ou falha, com instante persistido e sem efeitos físicos no storage |
| `ExecutionReservation` | Tentativa com chave de aquisição, executor, origem, destino diferente da origem e fim do lease posterior à criação |
| `ZipArchive` | Metadados do resultado disponível, com proprietário derivado do solicitante e retenção própria |

`ObjectReference` preserva bucket, chave e versão opcional sem normalizar o conteúdo. `VideoSegment` representa `[start, end)`. `ExtractionOptions` exige ao menos um trecho, ordem cronológica e ausência de sobreposição; trechos adjacentes são válidos. Sampling exige intervalo positivo explícito e all frames usa intervalo zero. Formato é obrigatoriamente PNG ou JPEG, sem default de formato. A coleção de trechos é copiada e não pode ser modificada após a criação.

`ExtractionResult` exige frames e bytes do ZIP positivos e duração de processamento não negativa. `ZipArchive.create` verifica os vínculos entre job, vídeo, tentativa e resultado; não aceita resultado de outra solicitação. A origem do vídeo permanece em `Video`, enquanto o job mantém sua identidade de vídeo; contratos de transporte e snapshots de execução serão mapeados pelos respectivos adapters. Durações usam `java.time.Duration`, preservando nanossegundos sem conversão para ponto flutuante; um futuro adapter do contrato Go deverá validar a faixa técnica int64 ao converter para nanossegundos.

A retenção automática confirmada é de 7 dias por padrão para vídeo (24h a 30 dias), a partir do upload concluído e aceito, e 15 dias para ZIP (24h a 60 dias), a partir da disponibilidade. Criar outro ZIP não renova a validade do vídeo. Os modelos podem representar histórico; esses campos não executam exclusão física, autorização ou bloqueio de acesso.

O domínio não tem máquina de estados de processamento. Aquisição idempotente, lease e concorrência de tentativas estão na coordenação interna validada localmente; renovação e desfechos únicos estão implementados internamente pela [RFC 0003](docs/rfcs/0003-ciclo-execucao.md). Evidência física, disponibilidade para download e efeitos de publicação do ZIP continuam pendentes. Construir um `ZipArchive` não confirma processamento no worker nem grava estado. Compartilhamento, notificações, expiração manual e mapeamento JPA não foram incluídos. O cadastro SQL de vídeo/job está disponível nos adapters de persistência. O domínio não depende do PostgreSQL nem cria novas regras de produto pendentes.

Falhas de invariantes usam `DomainValidationException`, sem status HTTP; o adapter de entrada será responsável pela tradução quando os casos de uso forem conectados. Testes do domínio ficam em `src/test/kotlin/.../domain`, separados das implementações, e não precisam de Spring ou banco.

## Rastreabilidade HTTP e logs

O [padrão de logs](docs/logging.md) é compartilhado com o worker: JSON por linha, `@timestamp`, `level`, `message`, `service.name`, `schema.version` e `event`. Integrações registram resultado e duração centralmente; o término HTTP MVC usa método/path sem query/status/duração, sem duplicar o stack de erro.

O serviço usa Spring MVC, Micrometer Tracing e o bridge OpenTelemetry existentes. O Logback com `FramoryxLogFormatter` inclui automaticamente os IDs do MDC no JSON e protege os campos canônicos contra sobreposição; logs da aplicação não precisam repetir os identificadores como argumentos.

| Campo no JSON | Origem | Propagação |
|---|---|---|
| `correlationId` | `X-Correlation-ID` | Preservado em chamadas HTTP internas |
| `journalId` | `X-Journal-ID` | Preservado em chamadas HTTP internas |
| `sessionId` | `X-Session-ID` | Preservado em chamadas HTTP internas |
| `requestId` | UUID gerado pelo serviço | Local à requisição; não reutiliza `X-Request-ID` recebido |
| `traceId` | Tracer, com extração W3C quando disponível | `traceparent`/`tracestate` pelo cliente instrumentado |
| `spanId` | Span ativo do tracer | Novo nos spans filhos e nas chamadas instrumentadas |

Os três headers customizados aceitam um valor não vazio e sem caracteres de controle. Na ausência, em branco, com caracteres de controle ou com múltiplos valores, o serviço gera um UUID substituto. Não há exigência de UUID para valores recebidos. Headers HTTP não distinguem maiúsculas de minúsculas.

A resposta devolve os três IDs efetivos e o `X-Request-ID` local. `X-Trace-ID`, `X-Span-ID` e `X-Request-ID` recebidos não definem o contexto. O protocolo W3C continua sendo processado pelo tracer. Os IDs são metadados de diagnóstico e não concedem autorização.

O filtro restaura somente seus quatro campos ao sair, inclusive em erros, preservando os demais campos do MDC. Redispatches ASYNC/ERROR reutilizam o contexto da requisição. O bridge mantém trace/span de acordo com o span ativo, inclusive quando o trace não é amostrado. Logs fora de uma operação não recebem IDs artificiais.

Spans graváveis recebem os atributos `requestId`, `correlationId`, `journalId` e `sessionId` quando o contexto estiver disponível. O filtro enriquece o span HTTP já iniciado; `RequestContextSpanProcessor` enriquece centralmente os novos spans, incluindo integrações e spans filhos. A lista de atributos é explícita, sem copiar campos arbitrários do MDC ou criar labels de métricas. `traceId` e `spanId` permanecem nos campos nativos do tracing. Sem contexto ou sem span gravável, nenhum identificador é inventado; a política de amostragem permanece inalterada.

No Grafana/Tempo, um exemplo de consulta pelos atributos é `{ span.correlationId = "identificador-da-jornada" }`. Os testes verificam os atributos dos spans concluídos no SDK, incluindo HTTP real local, sucesso, erro e tarefas concorrentes com contexto propagado. Isso não equivale a validar a ingestão em um APM remoto.

### Chamadas internas e tarefas

Para destinos internos autorizados a receber os três IDs, injete o `RestClient` com `@Qualifier("internalRestClient")`. Ele deriva do builder instrumentado do Spring Boot e adiciona somente os três headers customizados. O builder padrão e clientes para terceiros não recebem essa propagação customizada automaticamente. Não configure esses headers estaticamente em clientes reutilizados.

O `TaskDecorator` captura/restaura o contexto no executor de aplicação auto-configurado pelo Spring. O customizer de thread pool bulkhead aplica a propagação à configuração `default` do registry Resilience4j auto-configurado, incluindo instâncias que a herdam. Executors, registries ou configurações independentes criados manualmente precisam integrar explicitamente esses mecanismos. Não há propagação automática para threads arbitrárias ou coroutines.

Os IDs não são adicionados como tags de métricas. Métricas customizadas futuras devem usar `framoryx.app`.

## Respostas de erro

O `GlobalExceptionHandler` usa `ResponseEntityExceptionHandler` para conservar o tratamento HTTP do Spring MVC. O handler monta o envelope e registra a falha; mensagens de negócio e códigos HTTP da aplicação são definidos nas exceções, não no advice.

`DomainException`, `ExternalDomainException` e `ExternalServiceUnavaibleException` carregam `status` e `message`. Seus valores são preservados, inclusive quando personalizados. Erros MVC mantêm status, headers e detalhe resolvido pelo framework; suberros preservam as mensagens dos validadores. Exceções sem classificação HTTP recebem status 500 e mantêm sua mensagem. Mensagens ausentes continuam nulas. Não há tabela de mensagens, política de retry ou classificação de dependências no handler.

O envelope contém `status`, `timestamp` em epoch milliseconds, `message`, `path` sem query, `subErrors`. Os IDs de rastreabilidade são capturados automaticamente do MDC pelo Logback e não integram o corpo da resposta de erro. Não serializa Throwable, causa, stacktrace ou valor rejeitado. As mensagens das exceções e dos validadores fazem parte da resposta pública e devem ser escritas para esse uso.

O handler permanece Kotlin e usa SLF4J explicitamente, mantendo a API fluente e os logs estruturados. `@Slf4j` não é aplicada porque [Kotlin ignora anotações Lombok em classes Kotlin](https://kotlinlang.org/docs/lombok.html).

O log usa a API fluente SLF4J com `event=http.request.failed`, `http.status_code`, `http.request.method`, `url.path` e `exception.type`, incluindo a causa. O encoder Logback existente produz JSON e acrescenta os IDs do MDC. Falhas 5xx são registradas em ERROR e as demais em WARN. Os testes verificam os campos no JSON real, sem repetir IDs nos argumentos do logger.

O advice cobre exceções resolvidas pelo Spring MVC; erros em filtros/antes do dispatcher e falhas após resposta comprometida pertencem às suas fronteiras. Configurações de autenticação, persistência e políticas de resiliência permanecem fora desta implementação.

## Kubernetes local

`deploy/kind` e `deploy/k8s/local` descrevem um ambiente kind de laboratório com o serviço, PostgreSQL, RabbitMQ e Grafana LGTM no namespace `framoryx-media`, usando cluster e kubeconfig dedicados, Secret criado manualmente e dados efêmeros. O `Dockerfile` empacota o JAR gerado por `bootJar`. Nesta etapa foram feitas apenas validações estáticas; build, cluster e rollouts não foram executados. Veja o [guia de Kubernetes local](docs/kubernetes-local.md).

## Verificação

Com Java 25 configurado, execute `./gradlew test` e `./gradlew check bootJar`.

Os testes de observabilidade exercitam o filtro, sucesso/erro, concorrência, redispatch, executor Spring, thread pool bulkhead, cliente HTTP real local, W3C, spans filhos e JSON real do Logback. Exportadores OTLP ficam desabilitados nos testes. O bootstrap de teste exclui a auto-configuração JDBC para não exigir um banco nesta etapa; a configuração de produção do DataSource vem de `configs/database.yaml` e do ambiente; a suíte PostgreSQL habilita seu banco temporário explicitamente.

Referências: [tracing no Spring Boot](https://docs.spring.io/spring-boot/reference/actuator/tracing.html) e [MDC no Logback](https://logback.qos.ch/manual/mdc.html).

## Preparação de homologação

A CI valida PRs e pushes para `develop` e `main`. A prontidão do serviço e as definições de infraestrutura pendentes estão em [homologação](docs/homologacao.md).

A imagem local mantém a base Temurin 25 fixada por digest e atualiza explicitamente os pacotes Alpine de BusyBox e OpenSSL para as versões corrigidas presentes no Dockerfile. As versões são iguais em amd64 e arm64; a jornada coordenada no repositório do worker constrói e verifica as duas imagens com Trivy antes da execução no kind. Atualizações futuras desses pacotes devem preservar a compatibilidade nas duas arquiteturas e passar pelos mesmos scans.
