# Kubernetes local com kind

Guia para executar manualmente o serviço de mídia em um cluster kind dedicado, com PostgreSQL, RabbitMQ e Grafana LGTM no mesmo namespace. É um ambiente de laboratório: não representa desenho de produção, durabilidade, escala ou exposição pública.

## Situação da validação

Os manifests, o `Dockerfile` e o `.dockerignore` foram preparados sem execução de ambiente. Em 08/12/2026, a validação foi somente estática: render com `kubectl kustomize`, conferência do YAML gerado e de suas referências, `git diff --check` e Trivy 0.76.2 com checks embarcados, sem atualização remota. Os dez objetos do bundle ficaram consistentes, e Dockerfile/manifests não tiveram achados HIGH/CRITICAL. Nenhum comando de execução de ambiente foi realizado.

A execução deste bundle específico continua sem prova de rollout. Isso é diferente do laboratório coordenado no repositório do worker, que já construiu/escaneou a imagem de mídia em amd64/arm64 e comprovou mídia, worker, PostgreSQL, RabbitMQ e Grafana no kind, com ZIP real e teardown. Para testar essa jornada validada, use na raiz do worker `make kind-test MEDIA_DIR=/caminho/framoryx-srv-media`; consulte o [guia do worker](https://github.com/Framoryx/framoryx-worker-extract/blob/develop/docs/kubernetes-local.md). Os manifests deste guia são independentes e não devem receber a evidência de outro bundle.

## Escopo

| Item | Valor |
|---|---|
| Cluster kind | `framoryx-media-local`, um nó control-plane (`kindest/node:v1.35.0` com digest fixado), API em `127.0.0.1` |
| Contexto kubectl | `kind-framoryx-media-local`, sempre explícito |
| Kubeconfig | Arquivo dedicado em `$TMPDIR`, sem alterar o kubeconfig global |
| Namespace | `framoryx-media` |
| Manifests | `deploy/kind/cluster.yaml` e `deploy/k8s/local/` (Kustomize) |
| Imagem do serviço | `framoryx-srv-media:kind`, carregada no nó com `imagePullPolicy: Never` |

Quatro Deployments, todos com 1 réplica e estratégia `Recreate`, cada um com um Service `ClusterIP`:

| Deployment | Imagem | Portas do Service |
|---|---|---|
| `srv-media` | `framoryx-srv-media:kind` (local) | `8080` |
| `postgres` | `postgres:18-alpine` com digest | `5432` |
| `rabbitmq` | `rabbitmq:4.4.1-management-alpine` com digest | `5672`, `15672` |
| `grafana` | `grafana/otel-lgtm:0.41.1` com digest, a mesma versão usada no worker | `3000`, `4318` |

Fora do escopo: recursos de nuvem, Ingress, NodePort, LoadBalancer, KEDA, autoscaling, registry, PVC/StorageClass, backups, worker no mesmo namespace e novos endpoints de negócio. A API exposta continua limitada ao que já existe: `health`, `metrics` e `prometheus` do Actuator.

## Pré-requisitos e preflight

Ferramentas esperadas no host: Docker com Buildx, Java 25, kind e kubectl. Confirme os pré-requisitos antes de seguir; o guia não instala, atualiza nem reinicia ferramentas.

Referências de laboratório, não requisitos do produto:

- Pelo menos 8 GiB livres no disco do host e da VM do Docker, como margem para imagens, nó kind e volumes `emptyDir`.
- Docker com 4 CPUs e 6 GiB de memória. A soma dos limites dos containers é de 4 CPUs e 3,5 GiB; as requisições somam 0,6 CPU e 1,25 GiB.

Verificações somente de leitura:

```sh
df -h "$HOME"
docker version
docker buildx version
docker info --format '{{.NCPU}} CPUs, {{.MemTotal}} bytes, {{.Architecture}}'
docker system df
uname -m
java -version
kind version
kubectl version --client
```

Confira se a arquitetura do host (`uname -m`) corresponde à do daemon Docker (`linux/amd64` ou `linux/arm64`). Build, kind e `kind load` precisam usar o mesmo daemon Docker e a mesma arquitetura nativa; não há build multiplataforma neste fluxo. Se faltar espaço, libere-o com critério próprio; este guia não recomenda apagar configuração ou credenciais do Docker.

## Kubeconfig e contexto dedicados

Em cada terminal usado neste guia, defina o mesmo kubeconfig dedicado:

```sh
export KUBECONFIG="${TMPDIR:-/tmp}/framoryx-media-local.kubeconfig"
export KIND_EXPERIMENTAL_PROVIDER=docker
```

As variáveis valem apenas para o shell atual. O kubeconfig dedicado evita gravar no `~/.kube/config`; se o caminho já estiver em uso, escolha outro arquivo externo antes de criar o cluster. Todos os comandos `kubectl` abaixo passam `--context kind-framoryx-media-local` explicitamente; não use `kubectl config use-context` nem altere o contexto Docker global.

## Validação estática

Pode ser executada sem cluster e sem Docker:

```sh
kubectl kustomize deploy/k8s/local > "${TMPDIR:-/tmp}/framoryx-media-local.rendered.yaml"
grep -E '^kind:' "${TMPDIR:-/tmp}/framoryx-media-local.rendered.yaml" | sort | uniq -c
trivy config --severity HIGH,CRITICAL --exit-code 1 deploy/k8s/local
trivy config --severity HIGH,CRITICAL --exit-code 1 Dockerfile
```

O render deve gerar 1 Namespace, 1 ConfigMap com sufixo de hash, 4 Deployments e 4 Services. O Secret não aparece no render, porque é criado fora do Kustomize. Nenhum desses passos usa `--dry-run=server` nem contata um cluster.

## Imagem do serviço

O `Dockerfile` é somente de runtime: copia um JAR já gerado para `eclipse-temurin:25-jre-alpine` com digest fixado, executa como `65532:65532` e expõe `8080`. O contexto de build é uma allowlist no `.dockerignore`: entram apenas `Dockerfile`, `.dockerignore` e `build/libs/*.jar`. Código-fonte, configurações locais e credenciais não entram no contexto.

```sh
./gradlew bootJar --no-daemon
docker buildx build --load -t framoryx-srv-media:kind .
```

O `ARG JAR_FILE` aponta por padrão para `build/libs/framoryx-srv-media-0.0.1-SNAPSHOT.jar`, o artefato do `bootJar`. Não use o `*-plain.jar`, que não é executável. Se a versão do projeto mudar, informe o novo arquivo:

```sh
docker buildx build --load --build-arg JAR_FILE=build/libs/framoryx-srv-media-0.0.2-SNAPSHOT.jar -t framoryx-srv-media:kind .
```

## Cluster

```sh
kind create cluster --name framoryx-media-local --config deploy/kind/cluster.yaml --kubeconfig "$KUBECONFIG" --wait 180s
kubectl --context kind-framoryx-media-local get nodes
kind load docker-image framoryx-srv-media:kind --name framoryx-media-local
```

A imagem não vai para registry. Como o Deployment usa `imagePullPolicy: Never`, a imagem precisa ter sido carregada no nó antes do rollout; caso contrário, o pod fica em `ErrImageNeverPull`.

## Namespace e Secret

O Secret `media-local-credentials` é obrigatório, fica fora do Kustomize e é criado manualmente uma única vez, depois do namespace e antes do `apply -k`:

```sh
kubectl --context kind-framoryx-media-local apply -f deploy/k8s/local/namespace.yaml
kubectl --context kind-framoryx-media-local -n framoryx-media create secret generic media-local-credentials \
  --from-literal=database-username=framoryx \
  --from-literal=database-password="$(openssl rand -hex 24)" \
  --from-literal=rabbitmq-username=framoryx \
  --from-literal=rabbitmq-password="$(openssl rand -hex 24)"
kubectl --context kind-framoryx-media-local -n framoryx-media get secret media-local-credentials
```

O último comando mostra apenas a quantidade de chaves, sem exibir valores. Regras:

- As quatro chaves são `database-username`, `database-password`, `rabbitmq-username` e `rabbitmq-password`.
- O mesmo Secret fornece as credenciais ao serviço e às dependências; o init container recebe apenas o nome de usuário do banco.
- Não grave senhas, YAML de Secret ou arquivos `.env` no Git, e não imprima os valores no terminal.
- Não recrie o Secret a cada `apply`. O PostgreSQL e o RabbitMQ gravam as credenciais apenas na primeira inicialização com diretório de dados vazio; trocar o Secret depois não altera a credencial já gravada e faz o serviço falhar na autenticação.
- Sem o Secret, os pods ficam em `CreateContainerConfigError`. Não há credencial default nos manifests, e não devem ser inventadas.

## Aplicação dos manifests

Os comandos abaixo só devem ser executados quando decidir iniciar o ambiente, após criar namespace e Secret:

```sh
kubectl --context kind-framoryx-media-local apply --dry-run=server -k deploy/k8s/local
kubectl --context kind-framoryx-media-local apply -k deploy/k8s/local
kubectl --context kind-framoryx-media-local -n framoryx-media rollout status deployment/postgres --timeout=300s
kubectl --context kind-framoryx-media-local -n framoryx-media rollout status deployment/rabbitmq --timeout=300s
kubectl --context kind-framoryx-media-local -n framoryx-media rollout status deployment/grafana --timeout=300s
kubectl --context kind-framoryx-media-local -n framoryx-media rollout status deployment/srv-media --timeout=420s
kubectl --context kind-framoryx-media-local -n framoryx-media get pods,services
```

Ao inicializar, o Spring aplica as migrações Flyway `V1__create_media_registration` e `V2__enable_extraction_outbox` no banco vazio.

## Configuração

O ConfigMap `media-local-config` é gerado pelo `configMapGenerator`, recebe sufixo de hash automático e é injetado no serviço por `envFrom`. Não contém senhas. Alterar um literal no `kustomization.yaml` e reaplicar gera um novo nome e dispara rollout do `srv-media`.

| Variável | Valor local |
|---|---|
| `DATABASE_URL` | `jdbc:postgresql://postgres:5432/framoryx`, pool de 1 a 5 conexões |
| `RABBIT_MQ_HOST` / `RABBIT_MQ_PORT` | `rabbitmq` / `5672`, vhost `/` |
| `OUTBOX_RELAY_ENABLED` | `false` |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | `http://grafana:4318` |
| `OTEL_METRIC_EXPORT_INTERVAL` | `5000` (5s) |
| `MANAGEMENT_TRACING_SAMPLING_PROBABILITY` | `1.0` (100%, somente local) |
| `OTEL_LOGS_EXPORTER` | `none` |
| `SERVER_SHUTDOWN` / `SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE` | `graceful` / `20s` |
| `JAVA_TOOL_OPTIONS` | `-XX:MaxRAMPercentage=70.0 -Djava.io.tmpdir=/tmp` |

O relay do outbox permanece desligado por padrão neste bundle manual; para coordenação e consumidor já implementados, utilize o laboratório integrado do worker. As probes e a configuração já existentes no código não foram alteradas: os grupos de health e demais ajustes são overrides de ambiente.

Mudanças nas variáveis vindas do Secret só chegam ao serviço após `rollout restart`. Rotação de credenciais nas dependências é um procedimento separado; neste ambiente, o caminho simples é o reset completo do namespace.

## Probes, segurança e recursos

Serviço (`srv-media`), todas as probes em HTTP na porta `8080` do Actuator:

| Probe | Endpoint | Grupo |
|---|---|---|
| startup | `/actuator/health/liveness` | até 5 minutos (60 × 5s) |
| liveness | `/actuator/health/liveness` | somente `livenessState` |
| readiness | `/actuator/health/readiness` | `readinessState`, `db` e `rabbit` |

Dependências externas ficam somente na readiness: uma queda do banco ou do broker tira o pod do Service, sem reiniciar a JVM. Não inclua dependências na liveness.

O init container `postgres-ready` usa `pg_isready` para aguardar o PostgreSQL aceitar conexões TCP. Ele não valida autenticação; quem valida credenciais e esquema são o Flyway e o indicador `db` da readiness.

Segurança e recursos:

| Componente | Usuário | Sistema de arquivos | Recursos |
|---|---|---|---|
| `srv-media` | `65532:65532` | root read-only, `/tmp` em `emptyDir` de 128Mi | 200m/384Mi a 1 CPU/768Mi |
| `postgres` | `70:70` | root read-only; `emptyDir` em `/var/lib/postgresql` com `PGDATA=/var/lib/postgresql/18/docker`, além de `/var/run/postgresql` e `/tmp` | 100m/128Mi a 500m/256Mi |
| `rabbitmq` | `100:101` | root read-only; `emptyDir` em `/var/lib/rabbitmq`, `/var/log/rabbitmq` e `/tmp` | 100m/256Mi a 1 CPU/512Mi |
| `grafana` | padrão da imagem | root read-only; `emptyDir` em `/data` e `/tmp`; WAL, compactor e regras do Loki redirecionados para `/data` por argumentos | 200m/512Mi a 1,5 CPU/2Gi |

Todos usam `seccompProfile: RuntimeDefault`, `allowPrivilegeEscalation: false`, `capabilities.drop: [ALL]` e não montam token de ServiceAccount. O shutdown do Spring tem 20s por fase dentro dos 30s de `terminationGracePeriodSeconds` do pod.

O `MaxRAMPercentage=70` sobre o limite de 768Mi deixa cerca de 537Mi de heap máximo. É apenas uma referência para o bootstrap local, não um dimensionamento validado.

## Dados efêmeros

Todos os dados ficam em `emptyDir`:

- Sobrevivem ao restart de um container dentro do mesmo pod.
- São perdidos quando o pod é recriado (incluindo `rollout restart` de `postgres` ou `rabbitmq`), quando o namespace é removido ou quando o cluster é apagado.

Não há PVC, StorageClass nem backup, e isso não é um desenho de durabilidade de produção. Não use dados reais. Para voltar ao estado inicial, faça o reset conjunto do namespace (seção de limpeza), recriando o Secret em seguida, já que banco e broker também começam vazios.

## Observabilidade

- Traces e métricas OTLP vão para `grafana:4318`, com métricas a cada 5s e amostragem de 100%.
- Logs da aplicação saem em JSON no stdout (`OTEL_LOGS_EXPORTER=none`) e são lidos com `kubectl logs`. Não há ingestão automática no Loki.
- `/actuator/prometheus` expõe as métricas já existentes: pool Hikari (`hikaricp.*`, `jdbc.connections.*`) e Resilience4j, conforme as instâncias registradas. Não há métricas internas do servidor PostgreSQL.
- Readiness pronta significa banco e broker acessíveis, não que existe consumidor ativo ou que extração e geração de ZIP funcionam.

```sh
kubectl --context kind-framoryx-media-local -n framoryx-media logs deployment/srv-media -c postgres-ready
kubectl --context kind-framoryx-media-local -n framoryx-media logs deployment/srv-media -c media --tail=200
kubectl --context kind-framoryx-media-local -n framoryx-media get events --sort-by=.lastTimestamp
```

## Acesso por port-forward

Os Services são internos. Use port-forward sempre em `127.0.0.1`, nunca em `0.0.0.0`. Cada terminal precisa do mesmo `KUBECONFIG` exportado.

Serviço:

```sh
kubectl --context kind-framoryx-media-local -n framoryx-media port-forward --address 127.0.0.1 service/srv-media 18080:8080
```

```sh
curl -fsS http://127.0.0.1:18080/actuator/health/liveness
curl -fsS http://127.0.0.1:18080/actuator/health/readiness
curl -fsS http://127.0.0.1:18080/actuator/prometheus
```

Grafana, com acesso anônimo como Admin. Essa configuração serve somente para este ambiente local:

```sh
kubectl --context kind-framoryx-media-local -n framoryx-media port-forward --address 127.0.0.1 service/grafana 3300:3000
```

Abra `http://127.0.0.1:3300`.

RabbitMQ Management, opcional:

```sh
kubectl --context kind-framoryx-media-local -n framoryx-media port-forward --address 127.0.0.1 service/rabbitmq 15673:15672
```

Abra `http://127.0.0.1:15673` com o usuário `framoryx`. Para obter a senha sem imprimi-la no macOS, copie-a para a área de transferência:

```sh
kubectl --context kind-framoryx-media-local -n framoryx-media get secret media-local-credentials -o jsonpath='{.data.rabbitmq-password}' | base64 --decode | pbcopy
```

## Atualização do serviço

```sh
./gradlew bootJar --no-daemon
docker buildx build --load -t framoryx-srv-media:kind .
kind load docker-image framoryx-srv-media:kind --name framoryx-media-local
kubectl --context kind-framoryx-media-local -n framoryx-media rollout restart deployment/srv-media
kubectl --context kind-framoryx-media-local -n framoryx-media rollout status deployment/srv-media --timeout=420s
```

Como a tag é fixa, o restart é necessário para o pod usar a imagem recém-carregada. Reiniciar apenas o `srv-media` preserva os dados do PostgreSQL e do RabbitMQ.

## Limpeza

Pare primeiro o serviço, para que ele não fique tentando reconectar enquanto as dependências são removidas:

```sh
kubectl --context kind-framoryx-media-local -n framoryx-media scale deployment/srv-media --replicas=0
kubectl --context kind-framoryx-media-local -n framoryx-media wait --for=delete pod -l app.kubernetes.io/name=srv-media --timeout=60s
kubectl --context kind-framoryx-media-local delete -k deploy/k8s/local
```

O `delete -k` remove o namespace e, com ele, o Secret e todos os dados. Para reiniciar do zero, repita as seções de namespace, Secret e aplicação.

Para remover o cluster dedicado:

```sh
kind delete cluster --name framoryx-media-local --kubeconfig "$KUBECONFIG"
unset KUBECONFIG
```

Após confirmar a remoção do cluster, o arquivo de kubeconfig dedicado pode ser descartado manualmente. Preserve o kubeconfig global e arquivos de outros ambientes. Não apague outros clusters, imagens, volumes ou caches do Docker como parte deste guia.

## Alternativa: cluster do worker

O fluxo principal é autônomo. Como alternativa manual, é possível aplicar estes manifests no cluster kind do worker, usando o kubeconfig e o contexto daquele cluster e carregando a imagem com `--name` do cluster correspondente. Os namespaces continuam independentes: não há integração automática entre serviço e worker, e a coordenação entre eles permanece fora deste ambiente.

## Referências

- [kind — Quick Start](https://kind.sigs.k8s.io/docs/user/quick-start/), incluindo [carga de imagens](https://kind.sigs.k8s.io/docs/user/quick-start/#loading-an-image-into-your-cluster)
- [Kustomize no Kubernetes](https://kubernetes.io/docs/tasks/manage-kubernetes-objects/kustomization/)
- [Spring Boot Actuator — probes Kubernetes](https://docs.spring.io/spring-boot/reference/actuator/endpoints.html#actuator.endpoints.kubernetes-probes)
- [Spring Boot — Observability](https://docs.spring.io/spring-boot/reference/actuator/observability.html)
- [Imagem oficial do PostgreSQL](https://hub.docker.com/_/postgres)
