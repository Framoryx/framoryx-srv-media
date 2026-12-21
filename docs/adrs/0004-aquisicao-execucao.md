# ADR 0004 — Aquisição de execução com reserva única por job e lease pelo relógio do banco

- Estado: aceita; implementação interna validada localmente. Nenhum endpoint, cliente HTTP ou consumidor usa este fluxo.
- Data: 09/12/2026.
- Relacionados: [ADR 0001](0001-postgresql-metadados.md), [ADR 0002](0002-publicacao-outbox.md), [RFC 0002](../rfcs/0002-aquisicao-consulta.md), [contrato de coordenação](../contracts/extraction-coordination.md), [persistência](../database.md).

A [ADR 0005](0005-desfechos-execucao.md) complementa esta decisão com renovação, conclusão e falha internas. A [ADR 0007](0007-recuperacao-ack-duravel.md) acrescenta, por configuração opt-in, nova tentativa após lease expirado sem desfecho e o registro de esgotamento; sem ela, o comportamento descrito aqui permanece.

## Contexto

O [contrato de coordenação](../contracts/extraction-coordination.md) exige que o serviço de mídia atribua, de forma atômica e idempotente, uma tentativa com destino exclusivo e prazo de execução (lease), e que uma consulta sem efeitos informe se há tentativa vigente. A outbox ([ADR 0002](0002-publicacao-outbox.md)) entrega mensagens pelo menos uma vez; executores distintos podem receber o mesmo job. O banco é PostgreSQL ([ADR 0001](0001-postgresql-metadados.md)) e o serviço é a autoridade de relógio.

Renovação, conclusão, falha, recuperação, nova tentativa após expiração (D8), autenticação interna e transporte HTTP continuam sem decisão.

## Decisão

1. **Uma reserva por chave lógica.** `execution_reservations` guarda cada aquisição aceita, identificada por `attemptId` e única por `(job_id, acquisition_key)`. A chave pertence ao executor que a usou primeiro; ela não é credencial.
2. **Ponteiro da tentativa corrente.** `extraction_jobs.current_attempt_id` aponta a reserva corrente por chave estrangeira composta `(id, current_attempt_id) → execution_reservations(job_id, id)`, que impede apontar reserva de outro job.
3. **Serialização pelo job.** A aquisição bloqueia somente a linha do job com `SELECT ... FOR UPDATE OF job`. Vídeo, trechos e reservas são lidos sem bloqueio próprio; a disputa é decidida pela linha do job.
4. **Relógio do banco depois do lock.** O instante observado é `clock_timestamp()`, lido depois de obter o bloqueio. `now()` não é usado porque devolve o início da transação, que pode anteceder a espera pelo lock. `created_at` e `lease_expires_at` são calculados a partir desse instante e da duração configurada.
5. **Ordem de decisão** (sob o lock):
   1. Job inexistente: `job_not_found`.
   2. Chave já registrada para o job:
      - executor diferente: `forbidden`, sem dados da reserva;
      - reserva não corrente ou expirada: `attempt_obsolete`; a chave nunca é reciclada;
      - reserva corrente e vigente: mesma atribuição, mesmo destino e mesmo `leaseExpiresAt`, sem renovar e sem novo ID.
   3. Chave nova e reserva corrente vigente: `attempt_unavailable`.
   4. Chave nova e reserva corrente expirada: `job_not_eligible`. Nenhuma nova tentativa é criada (D8 em aberto).
   5. Job sem reserva: gerar `attemptId`, destino e lease; inserir reserva e ponteiro; commit antes de devolver o resultado.
6. **Destino exclusivo.** O destino é gerado a partir do `attemptId`. `UNIQUE (destination_bucket, destination_key)` impede reutilização, independentemente da versão. Um `CHECK` impede destino igual à origem em bucket e chave.
7. **Transação curta e local.** A transação abre e confirma dentro do adapter; transações ambiente são rejeitadas. Nenhuma chamada de rede ocorre dentro dela. A sessão bloqueada só é válida na thread e transação de origem e é invalidada ao final.
8. **Consulta sem lock.** A consulta usa uma única instrução SQL que lê ponteiro, reserva e `clock_timestamp()` no mesmo snapshot, sem bloqueio e sem mutação.

## Consequências

- Aquisições concorrentes do mesmo job serializam na linha do job; jobs diferentes não competem entre si.
- Repetir a mesma chave depois de perder a resposta devolve a mesma atribuição enquanto o lease vale. Depois da expiração, a chave fica obsoleta para sempre.
- Expirado o lease, o job permanece não elegível até existir política de recuperação. Esse comportamento é deliberadamente conservador: nenhuma tentativa nova nasce sem decisão de produto. Não há procedimento SQL manual aprovado para limpar o ponteiro ou liberar nova tentativa.
- O instante técnico em `timestamptz` tem precisão de microssegundos; a duração do lease é exigida em milissegundos exatos para que o valor aplicado seja o configurado.
- O lock de linha bloqueia a aquisição concorrente durante a transação; não há integração externa além do banco dentro dela. Não foi definido um timeout específico de aquisição neste incremento.
- `source` e destino ficam gravados na reserva. Isso não garante imutabilidade dos bytes nem existência do objeto no storage.

## Alternativas consideradas

| Alternativa | Motivo para não adotar |
|---|---|
| Somente restrição de unicidade, sem lock | Não decide sozinha entre chave repetida, reserva vigente e expirada; exigiria tratar conflitos como fluxo normal |
| `SERIALIZABLE` com repetição | Repetição automática e falhas de serialização sem ganho para um único job |
| `FOR UPDATE` em todas as tabelas lidas | Bloqueio desnecessário de vídeo e trechos, que não mudam neste fluxo |
| `now()` / `CURRENT_TIMESTAMP` | Instante do início da transação, anterior à espera pelo lock |
| Relógio da aplicação ou do worker | O serviço é a autoridade de tempo; relógios distribuídos divergem |
| Criar nova tentativa ao expirar | Antecipa D8 (retry, limite, classificação) sem decisão |

## Fora desta decisão

Endpoints e representação `Problem`, autenticação interna, renovação, conclusão, falha, recuperação, máximo de tentativas, retenção das reservas, cadência de renovação, ACK de consumo (D7), validação de evidências do storage e upload do ZIP.

Referências: [PostgreSQL, cláusula de bloqueio](https://www.postgresql.org/docs/current/sql-select.html#SQL-FOR-UPDATE-SHARE), [PostgreSQL, bloqueios de linha](https://www.postgresql.org/docs/current/explicit-locking.html#LOCKING-ROWS) e [PostgreSQL, `clock_timestamp()`](https://www.postgresql.org/docs/current/functions-datetime.html#FUNCTIONS-DATETIME-CURRENT).
