import argparse
import json
from pathlib import Path


def verify(report, ecosystem):
    if not isinstance(report, dict) or report.get("SchemaVersion") != 2 or not report.get("ArtifactName"):
        raise ValueError("Relatório Trivy ausente ou inválido.")
    results = report.get("Results", [])
    if results is None:
        results = []
    if not isinstance(results, list) or any(not isinstance(result, dict) for result in results):
        raise ValueError("Resultados Trivy inválidos.")
    for result in results:
        for section in ["Vulnerabilities", "Misconfigurations"]:
            findings = result.get(section) or []
            if not isinstance(findings, list):
                raise ValueError("Lista de achados Trivy inválida.")
            if any(item.get("Severity") in ["HIGH", "CRITICAL"] for item in findings):
                raise ValueError("O relatório contém achados HIGH ou CRITICAL.")
    if ecosystem == "config":
        if report.get("ArtifactType") != "repository":
            raise ValueError("O relatório não corresponde a uma análise de configuração.")
        return
    libraries = [result for result in results if result.get("Class") == "lang-pkgs" and result.get("Type") == ecosystem]
    packages = [package for result in libraries for package in result.get("Packages", [])]
    if not packages or not any("spring-boot" in package.get("Name", "") for package in packages):
        raise ValueError(f"Não há evidência de análise das dependências Spring no ecossistema {ecosystem}.")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("report", type=Path)
    parser.add_argument("ecosystem", choices=["gradle", "jar", "config"])
    args = parser.parse_args()
    try:
        verify(json.loads(args.report.read_text()), args.ecosystem)
    except (OSError, ValueError, KeyError, TypeError, AttributeError) as error:
        parser.exit(1, f"Falha na evidência de segurança: {error}\n")
    print("Relatório Trivy válido e sem achados HIGH/CRITICAL.")


if __name__ == "__main__":
    main()
