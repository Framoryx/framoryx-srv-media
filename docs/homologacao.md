# Preparação de homologação

## Estado verificável

O serviço persiste metadados e coordenação em PostgreSQL, publica solicitações por outbox/RabbitMQ e oferece as cinco operações de coordenação por HTTP mTLS opt-in; complete/fail exigem flag adicional. A jornada técnica com cliente Go, FFmpeg, armazenamento local e ZIP passou no host e no kind. Esse aceite não publica disponibilidade nem URL de download. Veja [arquitetura](arquitetura.md). A CI valida PRs e pushes para develop/main com os mesmos gates.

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

1. Preservar a prova técnica local já concluída e seus cenários de recuperação/ACK.
2. Implementar disponibilidade do ZIP, API pública e storage remoto somente nas respectivas etapas autorizadas.
3. Preencher conta/região, DNS, certificados, segredos, recursos e orçamento de HML.
4. Validar plano Terraform e valores Helm de HML, sem tratar arquivos existentes como recursos provisionados.
5. Exercitar restauração, rotação de certificados e falha/reinício com serviços gerenciados.
6. Executar smoke do envio até ZIP disponível antes de declarar o fluxo de produto completo.

EKS (mínimo inicial de um cluster, preparado para vários), Amazon MQ e PostgreSQL gerenciado/RDS são o destino aprovado. A base Terraform está no repositório de plataforma; sua presença não comprova apply. Configuração por aplicação e templates Helm reutilizáveis também existem. Não há evidência de HML provisionada, ECR/Argo entregando esta aplicação ou comunicação multicluster configurada.

## Referências

- [Coordenação e segurança](contracts/extraction-coordination.md)
- [Decisão de mTLS](adrs/0006-coordenacao-mtls.md)
- [Banco e métricas](database.md)
