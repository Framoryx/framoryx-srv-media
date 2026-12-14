# Preparação de homologação

## Estado verificável

O serviço persiste metadados e coordenação em PostgreSQL, publica solicitações por outbox/RabbitMQ e oferece acquire, lookup e renew por HTTP com mTLS opt-in. Complete e fail têm implementação interna; a exposição aguarda evidência física do resultado e efeitos de disponibilidade. A prova com o cliente Go real permanece pendente. A CI valida PRs e pushes para develop e main com os mesmos jobs.

Os manifests em deploy/k8s/local são uma prévia local. A promoção para homologação exige configuração específica e evidência de execução.

## Contrato operacional para os manifests

| Componente | Configuração necessária | Evidência antes da promoção |
| --- | --- | --- |
| Imagem | Referência imutável por digest, build aprovado | Scan e execução da imagem exata |
| PostgreSQL | Endpoint, credenciais externas, armazenamento durável e política de backup/restauração | Migrações, conectividade e restauração verificadas |
| RabbitMQ | Endpoint, credenciais externas e topologia compatível com o publisher | Confirms, mandatory e mensagem preservada em reenvio |
| Coordenação | Lease, bucket/prefixo, habilitação explícita | Aquisição concorrente e renovação com relógio do banco |
| TLS | Identidade do servidor, CA de clientes, client-auth need e URI SAN autorizada | Handshake Go–Spring, certificado indevido rejeitado |
| Probes | Listener de gestão e acesso restrito definidos | Startup, readiness e liveness funcionam com mTLS ativo |
| Observabilidade | Destino OTLP, coleta de logs e acesso às métricas | Jornada e conexões/pool/resiliência visíveis no APM |
| Encerramento | Prazo do pod alinhado ao desligamento do serviço | Requisições em andamento e outbox preservadas |

O mTLS atual protege todo o listener, inclusive Actuator. As probes HTTP Kubernetes existentes precisam ser revistas antes de habilitar TLS no mesmo listener. A terminação TLS que remove o certificado antes do serviço exige revisão do modelo de identidade; os headers enviados pelo cliente não comprovam essa identidade.

Certificados e chaves devem ser montados a partir do mecanismo de segredos do ambiente. A identidade operacional usa URI SAN exata e única, autorizada pela configuração do serviço. Emissão, renovação, revogação e distribuição da CA precisam ter responsáveis e procedimento de rotação testado.

## Sequência de implantação proposta

1. Exercitar cliente Go e servidor Spring com mTLS, dados de teste e PostgreSQL, registrando a prova da fronteira real.
2. Concluir validação do ZIP, disponibilidade e contrato de conclusão/falha.
3. Ligar processamento, armazenamento e consumo do worker com política de confirmação e recuperação aprovada.
4. Definir conta/região AWS, rede, plataforma Kubernetes, estratégia PostgreSQL/RabbitMQ, DNS, certificados, segredos e orçamento.
5. Criar Terraform com estado remoto protegido e revisão do plano; criar overlay de homologação com probes, recursos, rede e configuração dos serviços.
6. Executar smoke test do envio até o ZIP disponível e ensaio de falha/reinício.

A escolha entre serviços gerenciados e componentes no cluster permanece pendente. Os manifests e o plano Terraform devem refletir essa escolha antes da criação de recursos.

## Referências

- [Coordenação e segurança](contracts/extraction-coordination.md)
- [Decisão de mTLS](adrs/0006-coordenacao-mtls.md)
- [Banco e métricas](database.md)
