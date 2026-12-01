from pathlib import Path
import json
import re
import yaml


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
    return len(jobs)


if __name__ == "__main__":
    count = verify(Path(".github/workflows/ci.yml"))
    print(f"Workflow com {count} jobs, agregação completa e Actions fixas por SHA.")
