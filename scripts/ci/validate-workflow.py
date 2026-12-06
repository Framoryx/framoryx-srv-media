from pathlib import Path
import json
import re
import yaml

COVERAGE_SUITES = {
    "unit-tests": {"task": "test", "artifact": "testes-comuns", "containers": False},
    "integration-tests": {"task": "rabbitmqIntegrationTest", "artifact": "integracao-rabbitmq", "containers": True},
    "postgres-tests": {"task": "postgresIntegrationTest", "artifact": "integracao-postgres", "containers": True},
}


def steps_using(job, action):
    return [step for step in job.get("steps", []) if str(step.get("uses", "")).startswith(f"{action}@")]


def verify_suite(jobs, name, suite):
    job = jobs.get(name)
    if not job:
        raise ValueError(f"Suíte de cobertura ausente no workflow: {name}")
    if "wrapper-validation" not in job.get("needs", []):
        raise ValueError(f"Suíte deve depender da integridade do Gradle Wrapper: {name}")
    commands = [str(step.get("run", "")) for step in job.get("steps", [])]
    if not any(f"./gradlew {suite['task']} " in f"{command} " for command in commands):
        raise ValueError(f"Suíte não executa a tarefa Gradle esperada: {name}")
    if suite["containers"] and "docker info" not in commands:
        raise ValueError(f"Suíte com containers deve conferir o runtime antes dos testes: {name}")
    task = suite["task"]
    expected_paths = {f"build/jacoco/{task}.exec", f"build/test-results/{task}", f"build/reports/tests/{task}"}
    for step in steps_using(job, "actions/upload-artifact"):
        settings = step.get("with", {})
        if settings.get("name") != suite["artifact"]:
            continue
        paths = set(str(settings.get("path", "")).split())
        if step.get("if") == "always()" and settings.get("if-no-files-found") == "error" and expected_paths <= paths:
            return
    raise ValueError(f"Suíte sem evidência obrigatória preservada em qualquer resultado: {name}")


def verify_coverage(jobs):
    coverage = jobs.get("coverage")
    if not coverage:
        raise ValueError("Job de cobertura ausente no workflow.")
    if not set(COVERAGE_SUITES) <= set(coverage.get("needs", [])):
        raise ValueError("A cobertura deve depender de todas as suítes de teste.")
    downloads = {
        step.get("with", {}).get("name")
        for step in steps_using(coverage, "actions/download-artifact")
        if step.get("with", {}).get("path") == "build"
    }
    missing = {suite["artifact"] for suite in COVERAGE_SUITES.values()} - downloads
    if missing:
        raise ValueError(f"A cobertura não recupera em build as evidências: {', '.join(sorted(missing))}")
    for name, suite in COVERAGE_SUITES.items():
        verify_suite(jobs, name, suite)


def verify(path):
    workflow = yaml.safe_load(path.read_text())
    jobs = workflow["jobs"]
    required = jobs["required-checks"]
    if set(required["needs"]) != set(jobs) - {"required-checks"} or required.get("if") != "always()":
        raise ValueError("O agregador deve exigir todos os jobs internos, inclusive falhas e skips.")
    expected = json.loads(required["steps"][-1]["env"]["REQUIRED_JOBS"])
    if len(expected) != len(set(expected)) or set(expected) != set(required["needs"]):
        raise ValueError("A lista exigida pelo gate difere das dependências do agregador.")
    if workflow.get("permissions") != {"contents": "read"}:
        raise ValueError("O workflow deve usar apenas permissão de leitura do conteúdo.")
    if set(workflow.get("on", {})) != {"pull_request", "push", "workflow_dispatch"}:
        raise ValueError("O workflow deve usar somente os eventos de execução previstos.")
    for name, job in jobs.items():
        if "permissions" in job:
            raise ValueError(f"Job não deve substituir as permissões globais: {name}")
        if not job.get("name") or not job.get("timeout-minutes") or job.get("continue-on-error"):
            raise ValueError(f"Job sem nome/timeout ou tolerando falha: {name}")
        for step in job.get("steps", []):
            action = step.get("uses")
            if action and not re.fullmatch(r"[^@]+@[0-9a-f]{40}", action):
                raise ValueError(f"Action sem SHA fixo: {action}")
            if step.get("continue-on-error"):
                raise ValueError(f"Etapa tolerando falha no job {name}.")
    verify_coverage(jobs)
    return len(jobs)


if __name__ == "__main__":
    count = verify(Path(".github/workflows/ci.yml"))
    print(f"Workflow com {count} jobs, agregação completa, três suítes na cobertura e Actions fixas por SHA.")
