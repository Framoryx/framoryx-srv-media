import argparse
import json
from pathlib import Path

import yaml
from jsonschema import Draft202012Validator, FormatChecker
from openapi_spec_validator import validate


def resolve(document, value):
    visited = set()
    while isinstance(value, dict) and "$ref" in value:
        reference = value["$ref"]
        if not reference.startswith("#/") or reference in visited:
            raise ValueError(f"Referência externa ou circular inesperada: {reference}")
        visited.add(reference)
        value = document
        for part in reference[2:].split("/"):
            value = value[part.replace("~1", "/").replace("~0", "~")]
    return value


def check_references(document, value):
    if isinstance(value, dict):
        if "$ref" in value:
            resolve(document, value)
        for nested in value.values():
            check_references(document, nested)
    elif isinstance(value, list):
        for nested in value:
            check_references(document, nested)


def validator(document, schema):
    return Draft202012Validator(
        {"components": document.get("components", {}), **schema},
        format_checker=FormatChecker(),
    )


def check_examples(document):
    count = 0
    for route in document["paths"].values():
        for method, operation in route.items():
            if method not in ["get", "post", "put", "patch", "delete"]:
                continue
            sections = [(None, resolve(document, operation.get("requestBody", {})))]
            sections += [(code, resolve(document, response)) for code, response in operation["responses"].items()]
            for code, section in sections:
                for media in section.get("content", {}).values():
                    schema = media.get("schema")
                    if schema is None:
                        raise ValueError("Conteúdo de contrato sem schema.")
                    examples = [resolve(document, example)["value"] for example in media.get("examples", {}).values()]
                    if "example" in media:
                        examples.append(media["example"])
                    for example in examples:
                        validator(document, schema).validate(example)
                        if schema.get("$ref") == "#/components/schemas/Problem" and str(example["status"]) != str(code):
                            raise ValueError("O status do exemplo de erro difere da resposta HTTP.")
                        count += 1
    if count == 0:
        raise ValueError("Contrato sem exemplos verificáveis.")
    return count


def verify(directory):
    document = yaml.safe_load((directory / "extraction-coordination.openapi.yaml").read_text())
    validate(document)
    check_references(document, document)
    expected = {f"/internal/v1/extraction-coordination/{name}" for name in ["acquire", "lookup", "renew", "complete", "fail"]}
    if set(document["paths"]) != expected or any(set(route) != {"post"} for route in document["paths"].values()):
        raise ValueError("As cinco operações POST de coordenação não estão completas.")
    operations = [route["post"]["operationId"] for route in document["paths"].values()]
    if len(set(operations)) != 5:
        raise ValueError("operationId duplicado.")
    for route in document["paths"].values():
        names = {resolve(document, parameter)["name"].lower() for parameter in route["post"].get("parameters", [])}
        if "x-request-id" in names:
            raise ValueError("requestId é local e não deve integrar o contrato de entrada.")
    if "409" in document["paths"]["/internal/v1/extraction-coordination/lookup"]["post"]["responses"]:
        raise ValueError("Consulta sem efeitos não deve declarar conflito de tentativa.")
    count = check_examples(document)
    schema = json.loads((directory / "extraction-requested-v1.schema.json").read_text())
    Draft202012Validator.check_schema(schema)
    message = Draft202012Validator(schema)
    message.validate({"schemaVersion": 1, "jobId": "job-contract"})
    for invalid in [{}, {"schemaVersion": 2, "jobId": "job"}, {"schemaVersion": 1, "jobId": " "}, {"schemaVersion": 1, "jobId": "job", "traceId": "forged"}]:
        if not list(message.iter_errors(invalid)):
            raise ValueError("O schema AMQP aceitou uma mensagem inválida.")
    for number in [9007199254740993, 9223372036854775807]:
        decoded = json.loads(json.dumps(number))
        validator(document, {"$ref": "#/components/schemas/PositiveInt64"}).validate(decoded)
        if decoded != number:
            raise ValueError("Perda de precisão int64 no contrato.")
    return count


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--directory", type=Path, default=Path("docs/contracts"))
    args = parser.parse_args()
    count = verify(args.directory)
    print(f"Cinco operações de coordenação, referências locais, {count} exemplos e schema AMQP validados.")


if __name__ == "__main__":
    main()
