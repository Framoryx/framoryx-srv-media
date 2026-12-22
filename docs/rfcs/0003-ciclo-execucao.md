# RFC 0003 — Ciclo interno da execução e integração futura do worker

> Atualização em 21/12/2026: esta RFC preserva o recorte e as evidências da entrega original. As observações de ausência de consumidor, HTTP, ACK, recuperação e execução dos testes foram superadas pelas [RFC 0004](0004-recuperacao-desfechos-http.md) e [evidências atuais](../arquitetura.md#evidências-e-limites). Pendências de disponibilidade de ZIP e HML continuam abertas.

- Estado: implementação interna com testes comuns aprovados; validação PostgreSQL, transporte e autenticação pendentes.
- Data: 09/12/2026.
- Decisão: [ADR 0005](../adrs/0005-desfechos-execucao.md).
- Continuação: [RFC 0004](0004-recuperacao-desfechos-http.md) descreve recuperação opt-in, falha durável em acquire/lookup e rotas de desfecho. As menções abaixo à ausência de retry e de rota refletem o estado de 09/12/2026.
- Base: [aquisição e consulta](0002-aquisicao-consulta.md), [contrato HTTP](../contracts/extraction-coordination.md).

## Entrega

| Operação | Comportamento interno |
|---|---|
| Adquirir | Atribui somente job sem reserva; reconhece resultado aceito antes de tentar nova atribuição |
| Consultar | Devolve conclusão, tentativa ativa ou ausência de autorização vigente; nenhum efeito |
| Renovar | Exige executor e tentativa corrente vigente; estende sem reduzir |
| Concluir | Valida atribuição e persiste um resultado oficial por job; duplicatas idênticas preservam instante |
| Informar falha | Registra código/mensagem e encerra tentativa; duplicatas idênticas preservam instante |

`AttemptRequest`, `CompletionRequest` e `FailureRequest` recebem `executorId` da fronteira interna confiável. Nunca se usa correlation/request/session/journal ID como identidade operacional. Os casos de uso retornam `TransitionOutcome` selado; rejeições esperadas não são falhas de integração.

`ExecutionCompletion` e `ExecutionFailure` são registros imutáveis de desfecho. O primeiro contém o resultado e `completedAt`; o segundo contém `FailureReport` e `recordedAt`. Identificadores e código são não brancos; a mensagem deve ser não vazia, preservada literalmente conforme o schema, sem impor novo limite. O serviço não classifica automaticamente a falha nem promete retry.

## Consistência

A sessão bloqueada da [RFC 0002](0002-aquisicao-consulta.md) agora permite consultar reserva histórica, conclusão e falha, além de renovar ou registrar um desfecho. O banco verifica a relação job/tentativa e exclusão dos desfechos; o lock serializa as decisões. O resultado só é devolvido depois do commit. Resposta perdida ou falha de commit exige reconciliação, sem replay automático de processamento.

Uma nova conclusão exige vídeo e referência iguais à atribuição, com frames e tamanho positivos e duração não negativa. Comparação não normaliza strings de negócio; somente versão vazia/ausente é equivalente. Novos resultados incompatíveis retornam `invalid_request`; alteração de um resultado aceito retorna `result_conflict`.

Nova falha ou renovação após conclusão, falha ou vencimento retorna `attempt_obsolete`. Outro executor recebe `forbidden` antes do reconhecimento de duplicatas nas transições. Na aquisição, uma chave já registrada continua vinculada ao executor original, inclusive depois da conclusão: outro executor recebe `forbidden` antes de consultar o resultado aceito. Uma chave nova pode reconhecer a conclusão após a autorização externa do chamador, ainda pendente conforme o contrato.

## Observabilidade

As operações usam o observador central existente: spans `coordination.acquire`, `lookup`, `renew`, `complete` e `fail`; eventos `coordination.completed` e `coordination.failed`; timer `framoryx.app.coordination.operation` com `operation` e `outcome`. Os novos outcomes são `renewed`, `completed` e `failed`. `failed` como desfecho de processamento é resultado esperado em INFO; `error` indica exceção inesperada em ERROR.

Job e tentativa aparecem nos logs e spans, nunca em labels de métricas. Chave de aquisição, referências de objetos e código/mensagem técnica de falha não são logados como payload. IDs de contexto permanecem no MDC e atributos dos spans conforme a instrumentação existente. O timer conta chamadas, inclusive duplicatas, não resultados únicos.

## Fronteira com o worker

O cliente HTTP do worker é um incremento separado, testado com servidor local. Ele não comprova integração com este serviço: não há controller ou rota de coordenação registrada. O consumidor e o agendamento de renovação permanecem ausentes. A implementação Go não define política de ACK ou retry nem cria uma identidade autenticada.

## Verificação

Em 09/12/2026 passaram `./gradlew test bootJar --offline --no-daemon` (207 testes comuns, sem falhas, erros ou testes ignorados), compilação de produção/testes, `scripts/ci/check-contracts.py` (cinco operações, 65 exemplos e schema AMQP), 10 testes Python auxiliares da CI e `git diff --check`.

Foram acrescentados 24 métodos de teste comuns e 12 testes PostgreSQL de lifecycle. Os novos testes PostgreSQL foram compilados, mas não executados: o host permaneceu com aproximadamente 1,4–1,5 GiB livres, abaixo da margem de 2 GiB adotada após o incidente de falta de disco. Não foram iniciados containers, builds de imagem, pulls ou Kubernetes nesta etapa. A suíte PostgreSQL e a cobertura combinada desta revisão continuam pendentes; os resultados anteriores da RFC 0002 não substituem essa execução.

Cenários previstos nos testes PostgreSQL: renovação monotônica, rejeição de reserva expirada/encerrada, idempotência após vencimento, comparação semântica de versão, destinos incompatíveis, executor diferente, concorrência conclusão/falha e duplicatas, commit/rollback, migração V3 para V4 e observabilidade dos novos outcomes.

## Pendências

- Identidade interna e autorização antes de expor HTTP; representação Problem e conversões estritas int64.
- Evidências do storage e efeitos atômicos de disponibilidade/intenção de publicação antes de concluir o contrato completo.
- Cadência de renovação e prazos por ambiente.
- Recuperação, classificação de falhas, limite de tentativas e novo despacho (D8).
- Política de ACK e timeout de consumo (D7).
- Integração real do worker com armazenamento e processamento.
