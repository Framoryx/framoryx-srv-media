# Logs estruturados Framoryx

Serviço Spring e worker Go compartilham o schema `schema.version=1`: um objeto JSON por linha no stdout, nomes de campos em inglês e mensagens da aplicação em português. Mensagens de bibliotecas podem manter seu idioma original. Campos adicionais do runtime são permitidos.

| Campo | Tipo e origem |
|---|---|
| `@timestamp` | String RFC3339 em UTC, produzida pelo runtime |
| `level` | String de severidade, como DEBUG, INFO, WARN ou ERROR |
| `message` | Mensagem humana; quebras e aspas são escapadas no JSON |
| `service.name` | String com o serviço configurado, sem duplicar o alias `service` |
| `schema.version` | Número inteiro `1` |
| `event` | Identificador estável da ocorrência; `application.log` quando não fornecido |
| `event.outcome` | `success` ou `failure` no término de operações observadas |
| `duration_ms` | Número de milissegundos decorridos, quando aplicável |
| `traceId`, `spanId` | Identidade do span ativo via bridge de tracing/MDC |
| `correlationId`, `requestId`, `journalId`, `sessionId` | IDs disponíveis no contexto da operação; omitidos quando ausentes |
| `exception.type`, `exception.message` | Tipo e mensagem da exceção real, quando disponíveis |
| `stack_trace` | Stack Java escapado em uma única linha JSON, quando há Throwable |

Os nomes com ponto são chaves literais no JSON. `logger_name` e `thread_name` são campos adicionais do Spring. O worker pode incluir `source` quando configurado; Go não cria um stack Java. Os antigos aliases Go `time`, `msg` e `service` deixam de ser o contrato de saída; consumidores precisam usar os nomes canônicos.

## Enriquecimento e proteção

`FramoryxLogFormatter` usa o `StructuredLogFormatter` e o `JsonWriter` do Spring Boot, sem mapper/logging paralelo ou dependência nova. O Logback continua responsável pela emissão; o formatter lê os seis IDs do snapshot MDC do evento, refletindo o span ativo, inclusive sem amostragem. Pares de atributos do SLF4J não substituem horário, nível, mensagem, serviço, schema, identidade do logger/thread ou IDs. Tipo, mensagem e stack de erro vêm do Throwable real, sem aceitar substituições por atributos comuns.

IDs não são concatenados à mensagem nem repetidos em cada adapter. O filtro e os mecanismos de propagação existentes mantêm o escopo e o restauram ao terminar; o formatter não cria IDs. Logs fora de uma operação, como inicialização e encerramento, podem omiti-los. No worker, o `slog.Handler` recebe o `context.Context` explicitamente; chamadas sem contexto não descobrem automaticamente a goroutine ou a jornada.

A padronização dos campos não muda o contrato de headers. Spring e consumidor Go capturam correlation/journal/session recebidos e criam requestId local para cada operação. O worker valida os headers antes de formar seu contexto e não inventa journal/session ausentes. W3C propaga trace/span pela instrumentação nativa. Os identificadores disponíveis são enriquecidos no MDC/log e em atributos dos spans; não são labels de métricas. A regra histórica de correlationId exclusivamente UUID não descreve mais o transporte atual.

## Eventos do serviço

| Evento | Dados relevantes |
|---|---|
| `integration.started` | DEBUG; sistema/operação em execução |
| `integration.succeeded` | INFO; sistema/operação, resultado `success`, duração |
| `integration.failed` | ERROR; resultado `failure`, duração, exceção e código estável quando conhecido |
| `http.request.failed` | WARN para 4xx, ERROR para 5xx; método, path, status e exceção |
| `http.request.completed` | Resumo único do término MVC com método, path, status, resultado e duração |

O executor genérico produz os eventos de integração; adapters de banco/cliente não precisam repetir logger e cronômetro. Metadados operacionais seguros ficam em `context.*`. O handler mantém as mensagens da resposta vindas das exceções/validadores; os campos de log não impõem regras HTTP novas.

O interceptor central registra o término dentro do escopo da requisição, incluindo redispatch assíncrono MVC, sem reiniciar o cronômetro ou emitir o mesmo resumo duas vezes. O resumo não repete o stack já registrado pelo handler. Eventos de falha e término têm finalidades diferentes; contagens devem selecionar `event`, não somar indistintamente linhas ERROR. Actuator fica excluído desse resumo para evitar INFO repetitivo de probes/coletas. Falhas antes do MVC, desconexões sem conclusão MVC e logs de acesso do proxy pertencem às suas próprias fronteiras.

Exemplo de término de integração, sem dados de entrada:

```json
{"@timestamp":"2026-12-05T12:00:00Z","level":"INFO","message":"Integração concluída.","service.name":"framoryx-srv-media","schema.version":1,"event":"integration.succeeded","event.outcome":"success","integration.system":"postgresql","integration.operation":"register-extraction","duration_ms":8}
```

## Conteúdo e operação

Não registrar corpos HTTP/AMQP, bytes de vídeo/ZIP, cabeçalhos de autorização/cookies, credenciais, URLs assinadas, parâmetros SQL ou query strings. O término HTTP usa somente `requestURI`, sem query. Identidades técnicas, status, duração, contagens e códigos estáveis são informações operacionais; dados adicionais precisam de propósito claro e revisão.

O formatter não é um redator universal de strings: mensagens e atributos fornecidos pelo chamador também devem ser seguros. Erros PostgreSQL usam `logServerErrorDetail=false` para não incluir os valores de linhas nos detalhes do driver. Stack traces são preservados para diagnóstico dentro dessa limitação.

`LOG_LEVEL_ROOT` controla o nível global. Para investigar uma integração, prefira ajustar o logger/pacote correspondente, sem usar DEBUG global como configuração normal. Logs JSON no stdout não configuram coleta em Loki/APM nem exportação OTLP de logs. Ingestão e links de navegação entre logs/traces dependem da configuração do backend.

## Verificação

Os testes conferem JSON real do Logback, tipos e campos obrigatórios, spoofing de IDs/campos canônicos, exceção real, quebras de linha, concorrência, sucesso/erro HTTP e conclusão assíncrona única. O worker tem testes próprios do handler, contexto, normalização de erros e eventos de lifecycle. O cenário de banco com erro sensível continua verificando que os detalhes do registro não entram na cadeia de exceção nem no log.

Referência: [structured logging no Spring Boot](https://docs.spring.io/spring-boot/reference/features/logging.html).

## Relay da outbox

`DurableDispatchContext` restaura os três IDs duráveis, cria um `requestId` por tentativa e um span `outbox.publish`. O escopo isola observation, span e baggage do chamador e os restaura ao encerrar, inclusive em erro. O contexto W3C persistido continua o trace original; sem ele nasce uma raiz. O evento terminal `outbox.attempt.completed` inclui `jobId`, `messageId`, `event.outcome` e `duration_ms`. Valores de resultado: `published` (INFO), `retry_scheduled` e `claim_lost` (WARN), e `error` (ERROR). Os eventos `integration.*` continuam detalhando cada acesso ao banco/broker. Sucessos de claim usam DEBUG, inclusive quando encontram mensagem, evitando INFO por polling ocioso; falhas continuam ERROR. O evento terminal da tentativa permanece visível em INFO/WARN/ERROR.

O timer `framoryx.app.outbox.attempt` registra quantidade e duração por label `outcome`, com os mesmos quatro valores. Não usa IDs como labels e não contabiliza polls vazios. Não mede idade ou tamanho da fila, nem representa sucesso da extração. Falha de claim ocorre antes de conhecer a intenção/contexto e é registrada pelo executor PostgreSQL, sem inventar contexto de jornada.
