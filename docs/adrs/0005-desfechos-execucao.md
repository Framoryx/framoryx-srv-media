# ADR 0005 — Renovação e desfecho único da tentativa

- Estado: implementada internamente, testes comuns aprovados; validação PostgreSQL pendente. Sem rotas HTTP.
- Data: 09/12/2026.
- Complementa: [ADR 0004](0004-aquisicao-execucao.md), [RFC 0003](../rfcs/0003-ciclo-execucao.md).
- Atualização de 20/12/2026: a [ADR 0007](0007-recuperacao-ack-duravel.md) registra D7 e D8. Falha explícita passou a ser terminal para o job e é devolvida por acquire/lookup como `kind: failed`; complete e fail podem ser expostos por flag própria. O texto abaixo preserva a decisão original.

## Decisão

As cinco operações de coordenação usam a mesma linha de job como ponto de serialização. Aquisição, renovação, conclusão e falha obtêm `FOR UPDATE OF job` e usam o relógio PostgreSQL lido depois do bloqueio. A consulta continua uma instrução sem mutação e sem bloqueio de linha.

A migração V4 cria `execution_outcomes`: a chave primária da tentativa impede dois desfechos para a mesma tentativa; a chave estrangeira composta vincula tentativa e job; um índice único parcial impede duas conclusões oficiais para o mesmo job. Checks distinguem os campos de resultado dos campos de falha. Duração é armazenada em segundos e nanossegundos, sem passar por ponto flutuante.

Toda nova transição exige tentativa corrente, executor correspondente, ausência de desfecho e lease vigente. O adapter de persistência também verifica essas precondições antes da escrita. A identidade operacional é fornecida pela fronteira interna confiável; ela não substitui autenticação. Transações ambiente e uso da sessão em outra thread ou transação são rejeitados.

Renovação aplica `max(prazo atual, agora do banco + duração configurada)`. Ela nunca reduz o prazo nem reativa tentativa expirada ou encerrada. Repetições podem estender novamente; não representam idempotência temporal.

Conclusão idêntica já aceita devolve o mesmo registro e instante, inclusive depois do vencimento. Todos os campos semânticos do resultado são comparados; versão ausente e vazia são equivalentes, demais strings são preservadas. Conteúdo diferente para a tentativa aceita resulta em `result_conflict`. Vídeo e destino são verificados contra a atribuição; versão fixada exige correspondência literal.

Falha idêntica reconhece o registro anterior e preserva `recordedAt`; conteúdo diferente resulta em `failure_conflict`. Ela encerra a tentativa, sem classificar a falha como definitiva nem disparar retry. Conclusão e falha concorrentes não podem ser ambas aceitas. A autenticação futura deve ser verificada antes de qualquer leitura; nas mutações internas o executor vinculado é verificado antes de reconhecer duplicatas.

Aquisição e consulta retornam a conclusão já aceita. Na aquisição, se a chave já existe, o vínculo com o executor é verificado antes de devolver a conclusão; isso preserva a proteção de chave também após o desfecho. Tentativa com falha não aparece como ativa e não pode ser adquirida novamente, mesmo antes do vencimento. `Unassigned` não significa elegível. Recuperação após falha/expiração continua dependente de D8.

## Limites

O registro é aceite interno de metadados, não evidência física do ZIP. Não são criados `ZipArchive`, disponibilidade para download, expiração, notificações ou intenções de publicação de resultado. Esses efeitos exigem a definição de evidências de armazenamento e do instante de disponibilidade; o contrato HTTP completo continua proposto. A gravação isolada deste incremento não pode habilitar uma resposta HTTP de disponibilidade nem um ACK de consumo.

Não há endpoints, autenticação nova, consumidor, renovação automática, classificação de falhas, recuperação, limpeza de objetos, SDK ou infraestrutura adicional. Sem duração padrão de lease ou timeout específico de lock. O recurso continua desligado por padrão.
