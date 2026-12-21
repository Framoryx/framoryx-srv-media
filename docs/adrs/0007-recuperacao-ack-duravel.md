# ADR 0007 — Recuperação após lease expirado e ACK somente após desfecho durável

- Estado: aceita (D7 e D8 confirmados em 20/12/2026). Implementação no serviço com testes comuns aprovados localmente; testes PostgreSQL reais da recuperação aprovados localmente; prova local com consumidor Go, outbox, RabbitMQ, mTLS e ZIP real aprovada. A CI desta revisão é verificada separadamente.
- Data: 20/12/2026.
- Complementa: [ADR 0004](0004-aquisicao-execucao.md), [ADR 0005](0005-desfechos-execucao.md), [ADR 0006](0006-coordenacao-mtls.md), [RFC 0004](../rfcs/0004-recuperacao-desfechos-http.md).

## Contexto

As ADRs 0004 e 0005 deixaram pendentes o momento do ACK de consumo (D7) e a recuperação de execução interrompida (D8). Sem essas decisões, uma tentativa cujo lease expirasse sem desfecho deixava o job permanentemente inelegível, e o worker não tinha critério para confirmar a mensagem ao broker.

## Decisão

**D7 — ACK.** O consumidor só confirma a mensagem ao broker depois de obter do serviço um desfecho durável do job: `completed` ou `failed`, devolvido por `complete`, `fail`, `acquire` ou `lookup`. `attempt_obsolete`, `attempt_unavailable`, `job_not_eligible`, erros 5xx, timeouts e respostas inválidas não autorizam ACK. Enquanto não há desfecho, a mensagem permanece não confirmada; o worker não publica outra mensagem nem confirma antecipadamente.

**Chave de aquisição.** A `acquisitionKey` é um UUID aleatório gerado por entrega do broker e mantido em memória durante as repetições dessa mesma entrega. Ela não é derivada do `message_id`: uma redelivery é uma nova entrega e recebe nova chave. A mesma chave nunca cria nova tentativa nem transfere autorização a outro executor.

**D8 — recuperação.** A recuperação acontece somente no `acquire`, sob o bloqueio `FOR UPDATE` da linha do job e com o relógio PostgreSQL lido após o bloqueio. Uma chave nova cria outra tentativa apenas quando a reserva corrente expirou e não tem resultado aceito nem falha registrada. A nova tentativa recebe identidade e destino próprios; a reserva interrompida permanece no histórico e deixa de ser corrente, de modo que renovação, conclusão e falha da tentativa antiga recebem `attempt_obsolete`.

A recuperação é opt-in: `framoryx.coordination.recovery.enabled=false` por padrão, preservando o comportamento anterior (`job_not_eligible`). Quando habilitada, `framoryx.coordination.recovery.max-attempts` é obrigatório, positivo e sem default numérico. O máximo inclui a primeira tentativa.

**Esgotamento.** Se a reserva corrente expirou sem desfecho e o total de tentativas já atingiu o máximo, o serviço registra, na mesma transação e na tentativa interrompida, uma falha com código `attempts_exhausted` e mensagem em português. Esse registro usa um método dedicado do adapter que exige reserva corrente expirada e sem desfecho; não contorna as guardas de `fail`, que continuam exigindo lease vigente. Repetições devolvem o mesmo registro e `recordedAt`.

**Falha explícita é terminal.** Uma falha informada pelo executor encerra o job; não há retry automático de erro de processamento. A recuperação cobre apenas interrupção sem desfecho (lease expirado).

**Representação.** `acquire` e `lookup` passam a devolver falha durável da tentativa corrente como `{kind: "failed", jobId, attemptId, failure: {code, message}, recordedAt}`, inclusive para uma chave nova. A resposta da operação `fail` mantém o formato anterior, sem `kind`. A precedência de `completed` e o vínculo da chave com o executor são preservados.

**Rotas de desfecho.** `complete` e `fail` são registradas somente com a segunda flag `framoryx.coordination.http.outcomes-enabled=true` (default `false`), além de `framoryx.coordination.http.enabled`, com a mesma identidade mTLS, validação de body e limite de tamanho. O 200 dessas rotas é o aceite técnico de metadados declarados pelo executor: não cria `ZipArchive`, URL, disponibilidade para download nem expiração, e não atesta a existência física do objeto.

## Consequências

- Enquanto a mensagem continuar sem ACK, a recuperação no `acquire` é suficiente: a redelivery traz nova chave e encontra o job recuperável ou terminal. Não há scheduler, varredura periódica nem outbox adicional.
- Lease do serviço não é ACK, heartbeat nem extensão do prazo de entrega do broker. A relação entre a duração do lease e o `consumer_timeout`/delivery timeout do RabbitMQ precisa ser configurada por ambiente; se o broker devolver a mensagem antes do lease expirar, a nova entrega recebe `attempt_unavailable` e não deve confirmar.
- O worker precisa interpretar `kind: failed` também com a recuperação desligada, porque falha terminal deixou de ser `job_not_eligible`/`attempt_obsolete` no `acquire`.
- Não há política de produto para classificação de falhas, notificação ao usuário, disponibilidade do ZIP ou limite de tempo total do job.

## Limites e pendências

- Testes locais com PostgreSQL real aprovados: 66 cenários, incluindo recuperação, concorrência, esgotamento, rollback e guardas. A CI desta revisão é uma verificação separada.
- Observabilidade registra `attemptId` para falhas em acquire/lookup/fail e classifica `coordination.failure` como `attempts_exhausted` ou `reported` nos logs e spans, sem códigos ou mensagens arbitrários. Não distingue esgotamento novo de repetição nem recuperação de aquisição inicial.
- Valores de lease, máximo de tentativas e timeouts do broker por ambiente não são definidos aqui.
- Nenhuma infraestrutura paga, autenticação de usuário ou política de produção nova faz parte desta decisão.
