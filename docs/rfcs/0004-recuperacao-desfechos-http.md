# RFC 0004 — Recuperação de execução, falha durável e rotas de desfecho

- Estado: implementada no serviço, desligada por padrão; testes comuns aprovados localmente. Testes PostgreSQL reais aprovados localmente. Prova local com worker Go, outbox, RabbitMQ, mTLS e ZIP real aprovada; CI separada.
- Data: 20/12/2026.
- Decisão: [ADR 0007](../adrs/0007-recuperacao-ack-duravel.md).
- Base: [RFC 0002](0002-aquisicao-consulta.md), [RFC 0003](0003-ciclo-execucao.md), [contrato](../contracts/extraction-coordination.md), [OpenAPI](../contracts/extraction-coordination.openapi.yaml).

## Configuração

| Propriedade | Default | Regra |
|---|---|---|
| `framoryx.coordination.recovery.enabled` | `false` | Habilita nova tentativa após lease expirado sem desfecho |
| `framoryx.coordination.recovery.max-attempts` | Nenhum | Obrigatório e positivo quando a recuperação está habilitada; inclui a primeira tentativa |
| `framoryx.coordination.http.outcomes-enabled` | `false` | Registra `complete` e `fail`; exige `framoryx.coordination.http.enabled=true` |

## Ordem de decisão do `acquire`

Executada sob `FOR UPDATE OF job`, com o relógio do banco:

1. Chave existente com outro executor: `forbidden`.
2. Resultado aceito para o job: `completed`.
3. Falha registrada na tentativa corrente: `failed` (inclusive chave nova).
4. Chave existente: devolve a mesma atribuição se for a corrente e o lease estiver vigente; caso contrário `attempt_obsolete`.
5. Sem reserva corrente: cria a primeira tentativa.
6. Reserva corrente vigente: `attempt_unavailable`.
7. Reserva corrente expirada sem desfecho:
   - recuperação desligada: `job_not_eligible`;
   - total de tentativas menor que o máximo: cria nova tentativa com destino próprio e move o ponteiro corrente;
   - máximo atingido: registra `attempts_exhausted` na tentativa interrompida e devolve `failed`.

O adapter PostgreSQL valida as mesmas precondições antes de escrever: `recover` e `exhaust` exigem reserva corrente expirada e sem desfecho; `recover` atualiza o ponteiro somente se ele ainda aponta para a tentativa interrompida. Destinos continuam únicos pela restrição da V3.

## Consulta

`lookup` devolve `failed` somente para a tentativa corrente. Falhas de tentativas anteriores não são listadas. Reserva expirada recuperável continua `unassigned`, que não promete elegibilidade.

## Fluxo esperado do consumidor

1. Receber a entrega e gerar uma `acquisitionKey` aleatória, mantida em memória nas repetições dessa entrega.
2. `acquire`: `active` → processar e renovar; `completed`/`failed` → ACK sem processar; demais respostas → não confirmar.
3. Ao terminar, `complete` ou `fail`. Resposta 200 → ACK. Resposta incerta → repetir a mesma confirmação ou consultar `lookup`, sem reprocessar nem regravar o ZIP.
4. `attempt_obsolete` não autoriza ACK.

A mensagem permanece sem ACK enquanto não houver desfecho durável. O worker evita repetição imediata em laço; a política de espera entre devoluções pertence ao consumidor e ao broker.

## O que não muda

- Resposta de `fail` sem `kind`; contrato de `active` e `completed`.
- Aceite de conclusão continua sendo metadado técnico: sem `ZipArchive`, URL, disponibilidade, expiração ou verificação do objeto.
- Lease não é ACK nem heartbeat do broker.

## Verificação

- Testes comuns: recuperação, esgotamento, falha terminal, precedência de conclusão, propriedades e rotas mTLS de desfecho, executados com sucesso localmente pela coordenação.
- Testes PostgreSQL reais (`ExecutionRecoveryIntegrationTest`): retomada após expiração, concorrência com uma única nova reserva, chave antiga obsoleta e vinculada ao executor, destinos únicos, ausência de recuperação antes da expiração, esgotamento idempotente, falha explícita não recuperada, precedência de conclusão, rollback e rejeição do worker antigo. Aprovados localmente, incluindo concorrência, esgotamento e rollback.
- Prova local integrada com o worker Go aprovada: publicação real da outbox, aquisição/conclusão por mTLS, ZIP recuperado e validado, duplicata sem nova tentativa, quarentena, expiração real, recuperação e esgotamento. O laboratório encerrou processos e containers próprios e removeu a PKI temporária. Os jobs são fixtures técnicas; não representa API pública de upload/download. A evolução seguinte comprovou a mesma jornada em Kubernetes pelo laboratório coordenado no worker, com teardown; veja [evidências](../arquitetura.md#evidências-e-limites).
