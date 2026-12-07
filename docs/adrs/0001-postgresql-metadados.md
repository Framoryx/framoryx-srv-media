# ADR 0001 — PostgreSQL como banco principal e autoridade dos metadados

- Estado: aceita.
- Data: 06/12/2026, registrando decisões de 04/12/2026 e 05/12/2026.
- Relacionados: [ADR 0002](0002-publicacao-outbox.md), [persistência PostgreSQL](../database.md), [contrato de coordenação](../contracts/extraction-coordination.md).

## Contexto

O serviço de mídia precisa guardar vídeos, solicitações de extração, trechos e, nas próximas etapas, tentativas, leases e resultado oficial. Essas informações têm relações e invariantes fortes: um job referencia um vídeo existente, um resultado oficial por job, transições que dependem do estado vigente. Vídeos e ZIPs ficam no storage de objetos; o banco guarda referências e metadados.

O worker Go executa extrações, mas não escreve nas tabelas do serviço. A proposta original de propriedade dos dados está na decisão D1 do RFC 0001 do repositório `Framoryx/framoryx-worker-extract`.

## Decisão

1. PostgreSQL é o único banco principal do serviço de mídia e a autoridade dos metadados de vídeos, jobs, trechos e intenções de despacho. Tentativas, leases e resultado oficial, quando implementados, também ficam nesse banco.
2. O serviço Spring é o único escritor dessas tabelas. Outros componentes consultam ou alteram o estado somente por contratos do serviço.
3. Identidades, status, propriedade, referências e contadores críticos ficam em colunas e relações explícitas, com chaves estrangeiras, unicidade e restrições `CHECK`. Não há coluna genérica `JSONB` sem caso concreto.
4. Migrações são versionadas com Flyway em `db/migration`. Uma migração publicada é imutável: mudanças entram em uma nova versão.
5. Prazos técnicos que coordenam processos concorrentes usam o relógio do banco. Instantes de negócio fornecidos pela aplicação continuam explícitos nos registros.

Flyway, JDBC explícito (`JdbcClient`/`TransactionTemplate`) e PostgreSQL 18 nos testes de integração são escolhas técnicas da implementação. Versão de produção, hospedagem, backup e estratégia de permissões das migrações continuam por definir.

## Consequências

- Transações locais garantem atomicidade entre job, trechos e intenção de despacho ([ADR 0002](0002-publicacao-outbox.md)).
- Concorrência entre instâncias pode usar recursos do próprio PostgreSQL, como bloqueio de linhas, sem coordenador externo.
- Banco, broker e storage continuam sistemas separados, sem transação distribuída. Cada integração precisa de sua própria recuperação.
- Dados antigos que não atendam a novas regras exigem migração ou reconciliação explícita, não normalização silenciosa na leitura.
- Um segundo banco, documental ou de cache, exige necessidade medida e novo ADR.

## Alternativas consideradas

| Alternativa | Motivo para não adotar agora |
|---|---|
| Banco documental para metadados | O workload atual é relacional e transacional; adicionaria sincronização, backup e observabilidade sem ganho demonstrado |
| PostgreSQL com `JSONB` para o modelo principal | Esconderia invariantes em documento genérico; `JSONB` fica reservado a metadados técnicos variáveis com caso concreto |
| Escrita compartilhada entre serviço e worker | Dois escritores dificultariam regras como o bloqueio de expiração manual com extrações pendentes |

## Pendências

- Versão e hospedagem do PostgreSQL de produção, backup e retenção.
- Modelo de tentativas, leases e resultado oficial, a definir com o contrato de coordenação.
- Coleta de métricas internas do servidor PostgreSQL, além das métricas do pool já expostas.
