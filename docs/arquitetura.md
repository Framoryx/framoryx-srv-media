# Arquitetura do serviço de mídia

Revisão: 21/12/2026. Este mapa descreve a implementação na develop. Os diagramas Mermaid são a fonte versionada, renderizada pelo GitHub. [README](../README.md), [ADRs](adrs/0001-postgresql-metadados.md) e [contratos](contracts/extraction-coordination.md) complementam o mapa; diagramas não substituem os schemas.

## Estado das entregas

| Fronteira | Estado e limite |
|---|---|
| Domínio e aplicação | Implementados em Kotlin; aplicação depende das portas e do domínio |
| Persistência | PostgreSQL principal, JDBC explícito, Flyway V1–V4; serviço é o escritor dos metadados de negócio |
| Despacho | Outbox transacional, relay opt-in, RabbitMQ com confirms/returns; pelo menos uma vez |
| Coordenação | Cinco operações HTTP internas opt-in por mTLS; complete/fail com flag adicional |
| Execução Go | Implementada no perfil local, com FFmpeg, ZIP e storage interno ao pod; sem acesso direto ao banco |
| Kubernetes local | Jornada coordenada comprovada pelo laboratório do worker; bundle próprio de mídia é prévia independente |
| HML | EKS, Amazon MQ, RDS e GitOps previstos; bases declarativas não comprovam provisionamento |
| API de produto e storage remoto | Pendentes: upload/solicitação públicos, autorização de usuário, disponibilidade de ZIP, S3 e download |

## Mapa dos repositórios e fronteiras

| Repositório | Responsabilidade atual | Integração ainda necessária |
|---|---|---|
| [Mídia](https://github.com/Framoryx/framoryx-srv-media) | Domínio, PostgreSQL, outbox e coordenação técnica | API pública, disponibilidade de ZIP e efeitos de produto |
| [Worker](https://github.com/Framoryx/framoryx-worker-extract/blob/develop/docs/arquitetura.md) | Consumo, FFmpeg, ZIP, storage local e supervisão | S3, perfil remoto e operação HML |
| [Identidade e usuários](https://github.com/Framoryx/framoryx-srv-authenticator/blob/e6ab7f7da9484c1522c5b9bc377674663b0bacdd/docs/arquitetura.md) | Cadastro, consulta e autorização própria com HTTP Basic provisório | Contrato de identidade integrado; não participa do laboratório de extração |
| [Plataforma](https://github.com/Framoryx/framoryx-platform/blob/develop/docs/arquitetura.md) | Helm, GitOps e código Terraform HML genéricos | Bootstrap, provisionamento e entrega operacional |

O mapa documental do autenticador está em revisão na [PR 4](https://github.com/Framoryx/framoryx-srv-authenticator/pull/4); a referência acima aponta para sua revisão imutável, disponível antes do merge. A base do autenticador não comprova um fluxo OAuth2/OIDC ou emissão de tokens. O BFF é uma fronteira prevista, sem repositório/implementação encontrados nesta revisão; o desenho não escolhe seu contrato público.

## Contexto do sistema e interfaces previstas

```mermaid
flowchart LR
    User["Pessoa usuária · ator do produto"] -.->|"upload, solicitação e download PREVISTOS"| Public["Interface pública · integração pendente"]
    Public -.-> System["Framoryx · processamento de mídia"]
    Auth["Identidade e usuários<br/>Cadastro e HTTP Basic isolados"] -.->|"contrato de integração pendente"| Public
    subgraph Technical["Recorte técnico implementado e validado localmente"]
        Media["Serviço de mídia · metadados e coordenação"] --> Extract["Extração assíncrona · worker"]
        Extract -->|"desfecho técnico"| Media
    end
    System -.-> Technical
    Operator["Operação / desenvolvimento"] -->|"fixtures e laboratório com teardown"| Technical
```

As linhas tracejadas representam interfaces ou composição ainda pendentes. A pessoa usuária não chama diretamente a coordenação mTLS: essa fronteira autentica um executor técnico. O recorte validado não implementa a jornada pública desenhada como previsão. O autenticador possui implementação própria, ainda sem integração com esta jornada. Nenhum BFF, provedor OAuth2/OIDC ou serviço AWS é declarado operacional por este contexto.

## Visão de containers do recorte implementado

```mermaid
flowchart LR
    Fixture["Fixtures técnicas do laboratório"] -->|"inserção técnica direta"| PG
    Media["Serviço de mídia · Spring MVC / Kotlin"]
    Media -->|"metadados, outbox, reservas e desfechos"| PG[("PostgreSQL")]
    Media -->|"aviso persistente após commit, confirm e mandatory"| MQ["RabbitMQ"]
    MQ -->|"entrega manualmente confirmada"| Worker["Worker Go · perfil local"]
    Worker -->|"HTTPS mTLS · acquire / lookup / renew / complete / fail"| Media
    Worker -->|"processamento FFmpeg"| Files[("Vídeo e ZIP temporários no worker")]
    Media -->|"métricas e traces OTLP"| Grafana["Grafana LGTM · laboratório"]
    Worker -->|"métricas e traces OTLP"| Grafana
```

Fixtures não são API pública. O serviço monta referências bucket/key/version, mas não lê nem escreve bytes no storage. O worker devolve metadados pela coordenação; somente o serviço persiste o desfecho. Broker, banco e aplicações são acessados internamente no laboratório, com port-forwards temporários em loopback para as verificações. O mTLS identifica o executor por URI SAN única permitida; não autentica o usuário final.

## Componentes e direção de dependências

```mermaid
flowchart TD
    HTTP["adapter/in/coordination · rotas e identidade mTLS"] --> App["application · casos de uso e portas"]
    Relay["adapter/in/outbox · agendamento"] --> App
    App --> Domain["domain · invariantes Kotlin"]
    PGAdapter["adapter/out/persistence · JdbcClient / TransactionTemplate"] -.->|"implementa portas de saída"| App
    Publisher["adapter/out/broker · RabbitTemplate"] -.->|"implementa ExtractionDispatcher"| App
    Obs["adapter/observability · MDC, logs e spans"] -.->|"observa fronteiras"| App
```

`SubmitExtraction` cadastra job, trechos e intenção na mesma transação. `RelayExtraction` reserva uma intenção, publica fora da transação e registra confirmação depois do retorno positivo. `PostgresExecutionCoordinationStore` serializa alterações por job com lock de linha e relógio PostgreSQL. Domínio e casos de uso não implementam transporte, SQL ou bibliotecas de mensageria. As integrações compartilham `IntegrationExecutor`; os casos de coordenação usam `ObservedCoordination`.

## Sequência de execução e confirmação

```mermaid
sequenceDiagram
    participant Lab as Preparação técnica
    participant Media as Serviço de mídia
    participant DB as PostgreSQL
    participant MQ as RabbitMQ
    participant Worker as Worker Go
    participant Disk as Storage local do worker
    Lab->>DB: Fixture de vídeo, job e intenção
    Media->>DB: Relay reserva intenção e lê contexto
    Media->>MQ: Publica aviso persistente
    MQ-->>Media: Confirm positivo, sem return
    Media->>DB: Marca intenção publicada
    MQ->>Worker: Entrega sem ACK
    Worker->>Media: acquire por mTLS e chave de aquisição
    Media->>DB: Lock do job, relógio do banco e reserva
    Media-->>Worker: Tentativa, lease e destino exclusivos
    Worker->>Disk: Lê vídeo, extrai frames e grava ZIP
    Note over Worker,Media: renew durante processamento e cancelamento se perder a garantia
    Worker->>Media: complete com o mesmo resultado
    Media->>DB: Commit do desfecho técnico
    Media-->>Worker: Desfecho durável
    Worker->>MQ: ACK
```

O laboratório insere fixtures diretamente para alcançar a jornada técnica; no fluxo interno da aplicação, `SubmitExtraction` faz o cadastro transacional. Confirm do publisher não é ACK do consumidor nem conclusão do job. Se a resposta de complete/fail for incerta, o worker reconcilia sem reprocessar ou regravar o ZIP. Duplicata terminal reconhece o desfecho e confirma sem nova tentativa.

```mermaid
stateDiagram-v2
    [*] --> SemReserva
    SemReserva --> Ativa: acquire autorizado
    Ativa --> Ativa: renew com lease vigente
    Ativa --> Concluida: complete válido e commit
    Ativa --> Falha: fail explícito e commit
    Ativa --> Expirada: interrupção sem desfecho
    Expirada --> Ativa: acquire novo e recuperação habilitada abaixo do máximo
    Expirada --> Falha: máximo atingido e attempts_exhausted persistido
    Concluida --> [*]
    Falha --> [*]
```

Os nomes acima são estados conceituais, não um novo enum de domínio. Recuperação ocorre no acquire, sem scheduler de redespacho. Com recuperação desligada, a reserva expirada continua inelegível; nenhuma transição automática é prometida. Falha explícita é terminal. Chave antiga não adquire nova tentativa; resultado obsoleto é rejeitado. O máximo inclui a primeira tentativa e não tem default de produto. Mensagem inválida é preservada em quarentena confirmada antes de remover a entrega original; erros sem desfecho não autorizam ACK. [ADR 0007](adrs/0007-recuperacao-ack-duravel.md) registra a política.

## Rastreabilidade e operação

Correlation/journal/session recebidos são propagados no contexto durável da outbox e nos headers AMQP; requestId é local à operação. W3C mantém a continuidade de trace/span. Logs JSON usam schema comum e IDs disponíveis no MDC; os mesmos IDs enriquecem atributos dos spans. Job e tentativa não são dimensões de métricas. O prefixo customizado é `framoryx.app`; métricas nativas de JVM, Hikari e Resilience4j mantêm seus nomes. [Logs](logging.md) e [banco](database.md) detalham campos, limites e métricas.

Actuator expõe health, metrics e prometheus em modo de leitura; mTLS ativo abrange o listener inteiro, inclusive Actuator. Probes HTTP do bundle manual não devem ser reaproveitadas sem revisão no listener mTLS. Logs em stdout não significam coleta automática no Loki; rollout de Grafana e configuração OTLP não comprovam, sozinhos, consultas de jornada no APM.

## Evidências e limites

- PRs de mídia [11](https://github.com/Framoryx/framoryx-srv-media/pull/11) e [13](https://github.com/Framoryx/framoryx-srv-media/pull/13): testes comuns, contratos, PostgreSQL, RabbitMQ, cobertura e segurança aprovados; a segunda corrige pacotes da imagem.
- [CI integrada 50700228023](https://github.com/Framoryx/framoryx-worker-extract/actions/runs/50700228023): 29 jobs aprovados, com build/scan de worker e mídia em amd64/arm64. A revisão imutável de mídia usada foi `8deae768801a985af2e94d1cebc2dbdcbd46c652`.
- A jornada real no kind verificou outbox, mTLS, ZIP por conteúdo/CRC/frames/tamanho, origem preservada, duplicata, quarentena, renovação/expiração, recuperação com novo destino, rejeição do executor antigo e máximo de tentativas. Teardown do cluster, port-forwards e PKI foi confirmado.
- Para repetir, na raiz do worker: `make kind-test MEDIA_DIR=/caminho/framoryx-srv-media`. O [guia versionado](https://github.com/Framoryx/framoryx-worker-extract/blob/develop/docs/kubernetes-local.md) descreve ferramentas, limites e limpeza.
- Essas evidências não comprovam S3, disponibilidade pública, notificações, autorização de usuário, backup/restauração gerenciada, rotação de certificados, carga ou implantação HML. [Preparação de homologação](homologacao.md) mantém essas fronteiras explícitas.

## Pendências de arquitetura e documentação

A visão do produto completo ainda depende dos contratos públicos e dos fluxos de autenticação/BFF, indisponíveis neste serviço. Não há sequência pública de upload/download aprovada por estes diagramas. A disponibilidade de ZIP precisa ligar bytes armazenados, metadados e efeitos de publicação, preservando a propriedade das escritas no serviço. As bibliotecas compartilhadas de observabilidade e regras arquiteturais permanecem backlog; a implementação atual não depende delas.
