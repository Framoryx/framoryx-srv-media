# ADR 0002 — Publicação de solicitações por transactional outbox, pelo menos uma vez

- Estado: aceita e implementada no fluxo interno; parâmetros operacionais e políticas de produto continuam abertos.
- Data: 06/12/2026.
- Relacionados: [ADR 0001](0001-postgresql-metadados.md), [ADR 0003](0003-contexto-duravel.md), [RFC 0001](../rfcs/0001-solicitacao-outbox.md), [contrato AMQP v1](../contracts/extraction-requested-v1.md).

## Contexto

Aceitar uma extração e avisar o worker envolve dois sistemas: PostgreSQL e o broker. Publicar dentro da transação do banco segura conexões durante chamadas de rede e não torna os dois sistemas atômicos. Publicar depois do commit perde o aviso se o processo cair entre os dois passos.

O publisher AMQP já existe e usa RabbitMQ com publisher confirms, publicação `mandatory` e `message_id` estável. Ele devolve sucesso somente com confirm positivo e sem return; as falhas são `NOT_SENT`, `UNROUTABLE`, `REJECTED` e `UNKNOWN`. A tabela `extraction_dispatch_intents` já guarda uma intenção por mensagem, gravada na mesma transação do job.

## Decisão

1. Job, trechos e intenção de despacho são gravados na mesma transação. Nenhuma chamada ao broker ocorre dentro dela.
2. Um relay lê as intenções pendentes e as publica fora de qualquer transação. A entrega é **pelo menos uma vez**; o serviço não promete entrega exatamente uma vez.
3. Toda publicação de uma intenção usa o mesmo `message_id`. RabbitMQ não deduplica por essa propriedade; duplicatas no broker são esperadas e a deduplicação pertence ao consumidor.
4. A reivindicação de uma intenção (claim) é uma transação curta que seleciona uma linha elegível com `FOR UPDATE SKIP LOCKED` e grava um token UUID e um prazo de lease técnico de publicação calculado com o relógio do banco. Instâncias concorrentes pulam linhas já bloqueadas.
5. O token e o lease vigente cercam (fence) as atualizações seguintes. O relay só marca a intenção como publicada, ou agenda reenvio, se o token ainda for o da linha e o lease não tiver expirado. Esse lease técnico de publicação não tem relação com o lease de execução de uma tentativa no contrato de coordenação.
6. Confirm positivo sem return marca a intenção como publicada. `NOT_SENT`, `UNROUTABLE`, `REJECTED` e `UNKNOWN` agendam nova publicação da mesma mensagem após um intervalo. O publisher não repete internamente; a repetição é sempre um novo ciclo do relay.
7. Confirmação do broker significa aceite da publicação. Ela não indica consumo, aquisição, processamento nem ZIP disponível.

## Consequências

- Uma solicitação aceita permanece recuperável após reinício do processo ou indisponibilidade do broker.
- Duplicatas são possíveis em pelo menos três janelas: queda entre o confirm e o commit que marca a intenção como publicada; lease expirado durante uma publicação lenta, permitindo que outra instância publique; resultado `UNKNOWN` quando o broker aceitou a mensagem.
- Falha no commit que registra o resultado do relay é incerta: o estado é reconciliado pela linha, sem concluir que a mensagem se perdeu ou foi entregue.
- O consumidor idempotente e a coordenação de tentativas são pré-condições para habilitar o relay em ambiente integrado. Até lá o relay automático fica desabilitado por padrão.
- O lease de publicação precisa ser maior que o timeout de confirm para reduzir publicações concorrentes da mesma linha. Isso diminui, mas não elimina, a janela de duplicata.

## Alternativas consideradas

| Alternativa | Motivo para não adotar |
|---|---|
| Publicar dentro da transação | Rede dentro da transação e falsa sensação de atomicidade |
| Publicar após o commit, sem registro | Perda do aviso se o processo cair entre commit e envio |
| Change data capture (CDC) | Infraestrutura adicional sem necessidade no volume atual |
| Repetição dentro do publisher | Esconde tentativas do estado durável e mistura timeout de confirm com política de repetição |

## Fora desta decisão

Máximo de tentativas, fila de mensagens mortas (DLQ), classificação de falhas permanentes, consumidor do worker, momento do ACK de consumo (D7 do RFC do worker), coordenação HTTP e lease de execução. Esses pontos ficam para decisões próprias.

Referências: [PostgreSQL, cláusula de bloqueio e `SKIP LOCKED`](https://www.postgresql.org/docs/current/sql-select.html#SQL-FOR-UPDATE-SHARE) e [RabbitMQ, publisher confirms](https://www.rabbitmq.com/docs/confirms#publisher-confirms).
