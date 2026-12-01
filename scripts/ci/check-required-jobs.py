import json
import os
import sys


def verify(results, expected):
    if not isinstance(results, dict) or not expected or set(results) != set(expected):
        raise ValueError("A lista de resultados não corresponde a todos os jobs obrigatórios.")
    if any(not isinstance(result, dict) for result in results.values()):
        raise ValueError("Resultado de job inválido.")
    rejected = {name: result.get("result") for name, result in results.items() if result.get("result") != "success"}
    if rejected:
        raise ValueError(f"Jobs obrigatórios não aprovados: {rejected}")


def main():
    try:
        verify(json.loads(os.environ["JOB_RESULTS"]), json.loads(os.environ["REQUIRED_JOBS"]))
    except (KeyError, ValueError, TypeError, AttributeError) as error:
        sys.exit(f"Falha nas verificações obrigatórias: {error}")
    print("Todos os jobs internos obrigatórios foram aprovados.")


if __name__ == "__main__":
    main()
