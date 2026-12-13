# Configuração de implantação

O arquivo [config.yaml](config.yaml) sobrescreve os valores do chart compartilhado workload, versão 0.1.0, mantido em Framoryx/framoryx-platform. A configuração do serviço permanece neste repositório; os manifests reutilizáveis ficam no chart.

## Estado inicial

A implantação está desabilitada. A conta 000000000000, a região do endereço ECR e o digest formado por zeros são marcadores a substituir pelos dados reais e pelo digest de uma imagem aprovada. O destino hml-1 e o namespace framoryx-hml precisam existir e ser autorizados no Argo CD. Esta entrega não provisiona EKS, RDS ou Amazon MQ.

O Service é interno. A rota e o HPA ficam desabilitados. Os recursos reproduzem a referência local existente e precisam de medições antes de adotar capacidade de HML. A janela de inicialização das probes admite a partida da JVM e migrações.

## Preparação do ambiente

O Secret externo media-runtime deve fornecer DATABASE_URL, DATABASE_USERNAME, DATABASE_PASSWORD, RABBIT_MQ_HOST, RABBIT_MQ_PORT, RABBIT_MQ_USERNAME e RABBIT_MQ_PASSWORD. O ConfigMap contém somente parâmetros operacionais sem segredos. Endpoint OTLP e outras configurações específicas do ambiente devem ser fornecidos antes da habilitação.

O chart monta apenas referências a Secrets previamente disponíveis. A concessão de acesso AWS pela ServiceAccount depende de configuração de identidade da plataforma. O material de confiança e os endpoints de RDS e Amazon MQ devem ser definidos com validação TLS do ambiente.

Coordenação HTTP e relay da outbox permanecem explicitamente desabilitados. Para habilitar coordenação, definir lease, destino de ZIP e certificados/CA com as propriedades documentadas em [homologação](../docs/homologacao.md). O mTLS atual também protege o listener do Actuator; as probes HTTP deste arquivo precisam de revisão junto da separação dos listeners antes de ativar mTLS.

As probes atuais utilizam os endpoints de liveness/readiness já disponíveis. A remoção de uma probe ou alteração de parâmetros deve acompanhar a análise operacional do serviço.

## Evolução

Antes de deployment.enabled=true, publicar a versão do chart, atualizar imagem e destino, disponibilizar Secret e dependências, renderizar os manifests e validar a integração no ambiente. O desligamento do serviço e a retomada da outbox devem ser exercitados com o prazo configurado de 30 segundos.

A CI de configuração usa o workflow compartilhado da plataforma fixado em uma revisão Git. Ao atualizar o chart, atualize a revisão do workflow e platform-ref juntos. Essa validação também renderiza a configuração ativa em memória, mesmo quando a implantação está desabilitada.
