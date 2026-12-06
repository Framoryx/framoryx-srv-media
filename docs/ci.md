# Integração contínua do serviço de mídia

O workflow `CI do serviço de mídia` executa em pull requests para `main`, pushes em `main` e disparo manual. Os jobs são separados para expor o resultado de cada etapa no grafo do GitHub Actions. As Actions são fixas por SHA, o token tem somente `contents: read` e o checkout não persiste credenciais. Não há deploy, publicação de imagem ou validação do Copilot neste workflow.

## Jobs e dependências

| Job visível | Evidência ou gate |
|---|---|
| Validação do workflow | actionlint e sintaxe dos scripts |
| Integridade do Gradle Wrapper | Validação oficial do JAR do wrapper; checksum da distribuição configurado |
| Testes dos gates de CI | Casos positivos/negativos de cobertura, relatórios, agregação, contratos e artefato |
| Contratos de coordenação e mensagem | OpenAPI, referências locais, exemplos, schema AMQP e int64 exato |
| Testes comuns JVM | JUnit e `test.exec`, sem broker |
| Integração real com RabbitMQ | Testcontainers, JUnit e `rabbitmqIntegrationTest.exec` |
| Integração real com PostgreSQL | Testcontainers com banco temporário, migrações Flyway, JUnit e `postgresIntegrationTest.exec` |
| Cobertura mínima de 80% de linhas | Combinação dos três arquivos JaCoCo, sem excluir classes |
| Compilação e JAR executável | JAR Spring Boot com classes/dependências e SHA-256 |
| Segredos no histórico Git | Gitleaks no histórico completo, com resultados redigidos |
| Vulnerabilidades das dependências | Trivy no lock Gradle e validadores Python, incluindo dependências de desenvolvimento/teste |
| Vulnerabilidades do JAR executável | Trivy no JAR exato recuperado do build, depois de validar seu checksum |
| Configuração de infraestrutura | Trivy nas configurações compatíveis presentes no repositório |
| Verificações internas obrigatórias | Exige sucesso de todos os 13 jobs anteriores; falha, cancelamento, omissão e skip reprovam |

O workflow tem 14 jobs. Testes e build dependem do wrapper. Cobertura depende das três suítes (`unit-tests`, `integration-tests` e `postgres-tests`) e recupera em `build` os artefatos `testes-comuns`, `integracao-rabbitmq` e `integracao-postgres`; segurança do JAR depende do build. Os demais gates podem executar em paralelo. O agregador usa `always()` para não transformar um job anterior ignorado/falho em aprovação.

## Suítes e evidências de cobertura

| Suíte | Tarefa Gradle | Artefato | Conteúdo obrigatório |
|---|---|---|---|
| Testes comuns JVM | `test` | `testes-comuns` | `build/jacoco/test.exec`, `build/test-results/test`, `build/reports/tests/test` |
| Integração real com RabbitMQ | `rabbitmqIntegrationTest` | `integracao-rabbitmq` | `build/jacoco/rabbitmqIntegrationTest.exec`, `build/test-results/rabbitmqIntegrationTest`, `build/reports/tests/rabbitmqIntegrationTest` |
| Integração real com PostgreSQL | `postgresIntegrationTest` | `integracao-postgres` | `build/jacoco/postgresIntegrationTest.exec`, `build/test-results/postgresIntegrationTest`, `build/reports/tests/postgresIntegrationTest` |

Os uploads usam `if: always()` e `if-no-files-found: error`: evidências são preservadas também em falhas e a ausência de qualquer caminho reprova o job. As duas suítes de integração conferem o runtime com `docker info` antes de executar.

A suíte PostgreSQL executa os testes marcados com a tag `postgres-integration` e um banco temporário criado pelo Testcontainers durante a execução. A CI não usa base externa nem serviço de banco fixo; configuração e credenciais reais são fornecidas por ambiente fora dos testes.

`validate-workflow.py` reprova o workflow se a cobertura não depender das três suítes, se faltar o download de algum dos três artefatos com `path: build`, se uma suíte não executar sua tarefa Gradle, se uma suíte de integração omitir `docker info`, ou se o upload de evidências não for `always()`, tolerar ausência de arquivos ou omitir algum dos caminhos acima.

## Execução local

Com Java25 disponível:

```sh
./gradlew test
./gradlew qualityCheck bootJar
```

`test` e `check` continuam sem depender do Docker. As suítes que exigem runtime Docker podem ser executadas isoladamente:

```sh
./gradlew rabbitmqIntegrationTest
./gradlew postgresIntegrationTest
```

`qualityCheck` executa as suítes e o gate global de cobertura, exigindo runtime Docker para o broker e o banco temporários. A tarefa `ciCoverageVerification` também pode ser executada isoladamente sobre as evidências produzidas pelas suítes; se qualquer `.exec`, classe de produção ou XML esperado faltar, ela falha.

O relatório combinado fica em `build/reports/jacoco/ciCoverageReport/ciCoverageReport.xml`, com HTML ao lado. O gate mede `LINE/COVEREDRATIO >= 0.80` sobre todo o código de produção do serviço. Não há exclusões personalizadas, compensação entre serviços ou arredondamento para aprovar abaixo do limite. Cobertura não prova qualidade das asserções.

Para os contratos e os próprios gates, use um ambiente Python3.14 isolado:

```sh
python3 -m venv /tmp/media-ci-validators
/tmp/media-ci-validators/bin/python -m pip install --require-hashes -r scripts/ci/requirements.txt
PYTHONDONTWRITEBYTECODE=1 /tmp/media-ci-validators/bin/python -m unittest discover -s tests/ci -p '*_test.py'
/tmp/media-ci-validators/bin/python scripts/ci/check-contracts.py
/tmp/media-ci-validators/bin/python scripts/ci/validate-workflow.py
```

Os requisitos são fixos com hashes em `scripts/ci/requirements.txt`; `requirements.in` registra as três dependências diretas. O build usa `gradle.lockfile` com lock estrito de todas as configurações. Alterar dependências exige atualizar o lock deliberadamente; a CI não usa `--write-locks` para aceitar mudanças implícitas.

## Segurança e artefatos

`install-tool.sh` instala actionlint1.7.12, Gitleaks8.30.1 e Trivy0.76.2 em Linux x86_64, verificando SHA-256 antes de executar os binários. Achados HIGH/CRITICAL bloqueiam inclusive quando não há correção disponível. Não existe `ignore-unfixed`, descarte silencioso de scanner, `continue-on-error` ou lista de exceções nesta entrega. Uma exceção futura precisa ser revisada com achado, motivo, responsável e validade.

Um scan sem evidência de pacotes Java/Spring do ecossistema esperado reprova. Gitleaks requer histórico completo; a configuração impede checkout raso nesse job. Relatórios, JUnit, cobertura e JAR/checksum são preservados por sete dias. Ausência de artefato esperado reprova o upload; relatórios são preservados também nos caminhos de falha.

Não existe Dockerfile/imagem de produção neste repositório; o artefato entregue e analisado é o JAR. Não há gate de imagem final fictício. O scanner de configuração pode registrar zero arquivos compatíveis; nesse caso a evidência é não aplicável, não uma certificação de infraestrutura inexistente. O workflow tem validação própria de permissões, Actions fixas e agregação completa.

## Sonar e ativação remota

A escolha do SonarQube Cloud externo já informada foi preservada, sem duplicar scanner ou criar job artificial de aprovação. A consulta de checks em `main` não apresentou check externo de Sonar nesta entrega. Não se declara Quality Gate Sonar aprovado. O XML JaCoCo está preparado para importação pela integração escolhida.

Depois de publicar a branch/PR e verificar a execução real, configure a proteção de `main` para exigir `Verificações internas obrigatórias` e o check real de Sonar quando observado. O arquivo de workflow sozinho não altera proteção da branch e testes locais não equivalem a execução nos runners do GitHub.

## Contratos e implementação

A CI valida o [contrato de coordenação](contracts/extraction-coordination.md), o OpenAPI3.1.1 e o [despacho AMQPv1](contracts/extraction-requested-v1.md). Os exemplos passam por validação de schema e formato; a ferramenta não busca referências externas durante essa verificação.

Coordenação HTTP permanece proposta0.1.1-draft: endpoints, persistência da coordenação de tentativas/leases e mecanismo de autenticação ainda não existem. O cadastro SQL inicial de vídeo/job/intenção é descrito em [persistência PostgreSQL](database.md). Validação OpenAPI não comprova transações, concorrência, lease, autorização ou recuperação durável; esses testes dependem da implementação futura. O `message_id` estável não é suficiente como chave de aquisição de um executor.
