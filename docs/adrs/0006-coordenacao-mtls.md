# ADR 0006 — Coordenação HTTP protegida por TLS mútuo

- Estado: implementada para acquire, lookup e renew, desligada por padrão; testes comuns aprovados localmente. Sem validação PostgreSQL, CI remota ou ponta a ponta com o worker.
- Atualização de 20/12/2026: complete e fail usam a mesma identidade mTLS e só são registradas com `framoryx.coordination.http.outcomes-enabled=true`, conforme a [ADR 0007](0007-recuperacao-ack-duravel.md).
- Data: 10/12/2026.
- Complementa: [ADR 0004](0004-aquisicao-execucao.md), [ADR 0005](0005-desfechos-execucao.md), [contrato de coordenação](../contracts/extraction-coordination.md).

## Contexto

Os casos de uso de coordenação recebem `executorId` de uma fronteira interna confiável. Expor rotas exigia identidade técnica do worker que não pudesse ser declarada pelo próprio chamador em body, headers ou IDs de rastreabilidade.

## Decisão

O serviço exige TLS mútuo e deriva `executorId` do certificado do cliente. O valor é a única URI SAN do certificado folha validado pelo handshake; a URI precisa constar em `framoryx.coordination.http.executors`, lista explícita configurada pelo operador.

- A exposição é opt-in (`framoryx.coordination.http.enabled=false` por padrão) e depende dos casos de uso de coordenação, que exigem PostgreSQL.
- A aplicação não sobe com a exposição ligada sem `server.ssl` com identidade do servidor e `client-auth=need`, ou sem lista de executores válida.
- Sem certificado ou com CA não confiável, a conexão falha no handshake. URI ausente, múltipla ou fora da lista resulta em `403 forbidden` antes de ler o body ou consultar estado.
- Acquire, lookup e renew são registrados com a exposição habilitada. A evolução da ADR 0007 permite também complete/fail com `framoryx.coordination.http.outcomes-enabled=true`, sem prometer disponibilidade de ZIP.
- O body exige `application/json` e no máximo 64 KiB. Representações e `Problem` são os mesmos das operações internas.
- As rotas são funcionais (`RouterFunction`) criadas pela auto-configuração, para não serem registradas por varredura de componentes quando a exposição estiver desligada.
- Nenhum certificado, domínio, URI ou CA é fixado no código. Testes geram credenciais efêmeras com `keytool`.

## Consequências

O TLS mútuo vale para todo o listener HTTP. Com a exposição ligada, outras rotas do mesmo listener, inclusive Actuator, também exigem certificado de cliente; separar listeners fica pendente. A lista de executores autoriza todas as operações expostas; não há permissão por operação. Rotação, revogação (CRL/OCSP) e emissão dos certificados são responsabilidade operacional ainda não definida. O cliente Go está ligado ao consumidor no perfil local; a jornada entre as implementações foi comprovada no host e no kind. Isso não resolve emissão/rotação de certificados em HML.
