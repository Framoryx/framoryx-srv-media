import copy
import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

from jsonschema import ValidationError
import yaml

ROOT = Path(__file__).resolve().parents[2]


def load(name):
    spec = importlib.util.spec_from_file_location(name.replace("-", "_"), ROOT / "scripts/ci" / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


coverage = load("check-coverage")
jobs = load("check-required-jobs")
trivy = load("check-trivy-report")
contracts = load("check-contracts")
workflow = load("validate-workflow")
artifact = load("prepare-artifact")


class GateTests(unittest.TestCase):
    def test_coverage_rejects_missing_malformed_empty_and_below_threshold(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "coverage.xml"
            for value in [None, "<report>", "<report/>", '<report><counter type="LINE" covered="0" missed="0"/></report>', '<report><package><class/></package><counter type="LINE" covered="79" missed="21"/></report>']:
                with self.subTest(value=value):
                    if value is not None:
                        path.write_text(value)
                    with self.assertRaises(Exception):
                        coverage.verify(path)
            path.write_text('<report><package><class/></package><counter type="LINE" covered="80" missed="20"/></report>')
            self.assertEqual(coverage.verify(path)[:2], (80, 20))

    def test_required_jobs_accept_only_exact_complete_success(self):
        jobs.verify({"tests": {"result": "success"}}, ["tests"])
        for result in ["failure", "cancelled", "skipped", None]:
            with self.subTest(result=result), self.assertRaises(ValueError):
                jobs.verify({"tests": {"result": result}}, ["tests"])
        for value in [{}, {"tests": None}, {"other": {"result": "success"}}]:
            with self.subTest(value=value), self.assertRaises(ValueError):
                jobs.verify(value, ["tests"])

    def test_security_requires_recognized_java_packages_and_blocks_all_high_findings(self):
        report = {"SchemaVersion": 2, "ArtifactName": "app", "Results": [{"Class": "lang-pkgs", "Type": "jar", "Packages": [{"Name": "org.springframework.boot:spring-boot"}]}]}
        trivy.verify(report, "jar")
        for candidate in [{}, {"SchemaVersion": 2, "ArtifactName": "app"}, {**report, "Results": []}]:
            with self.subTest(candidate=candidate), self.assertRaises(ValueError):
                trivy.verify(candidate, "jar")
        bad = copy.deepcopy(report)
        bad["Results"][0]["Vulnerabilities"] = [{"Severity": "HIGH", "VulnerabilityID": "CVE-TEST"}]
        with self.assertRaises(ValueError):
            trivy.verify(bad, "jar")
        with self.assertRaises(ValueError):
            trivy.verify(report, "gradle")

    def test_security_configuration_allows_no_applicable_files_but_not_invalid_artifacts(self):
        trivy.verify({"SchemaVersion": 2, "ArtifactName": ".", "ArtifactType": "repository"}, "config")
        with self.assertRaises(ValueError):
            trivy.verify({"SchemaVersion": 2, "ArtifactName": ".", "ArtifactType": "unknown"}, "config")

    def test_executable_jar_is_required_and_checksum_describes_exact_uploaded_bytes(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "source"
            destination = Path(directory) / "dist"
            source.mkdir()
            with self.assertRaises(ValueError):
                artifact.prepare(source, destination)
            jar = source / "service.jar"
            with zipfile.ZipFile(jar, "w") as archive:
                archive.writestr("BOOT-INF/classes/Application.class", b"bytecode")
            with self.assertRaises(ValueError):
                artifact.prepare(source, destination)
            with zipfile.ZipFile(jar, "a") as archive:
                archive.writestr("BOOT-INF/lib/dependency.jar", b"dependency")
            artifact.prepare(source, destination)
            target = destination / "framoryx-srv-media.jar"
            self.assertEqual(jar.read_bytes(), target.read_bytes())
            self.assertTrue((destination / "framoryx-srv-media.jar.sha256").read_text().startswith(hashlib.sha256(target.read_bytes()).hexdigest()))

    def test_coordination_schemas_reject_unknown_fields_invalid_intervals_and_lossy_numbers(self):
        document = yaml.safe_load((ROOT / "docs/contracts/extraction-coordination.openapi.yaml").read_text())
        acquisition = contracts.validator(document, {"$ref": "#/components/schemas/AcquisitionRequest"})
        acquisition.validate({"jobId": "job", "acquisitionKey": "executor-key"})
        for value in [{"jobId": "job"}, {"jobId": " ", "acquisitionKey": "key"}, {"jobId": "job", "acquisitionKey": "key", "extra": True}]:
            with self.subTest(value=value), self.assertRaises(ValidationError):
                acquisition.validate(value)
        integer = contracts.validator(document, {"$ref": "#/components/schemas/PositiveInt64"})
        for value in [0, -1, 9223372036854775808, 1.5, True]:
            with self.subTest(value=value), self.assertRaises(ValidationError):
                integer.validate(value)
        options = contracts.validator(document, {"$ref": "#/components/schemas/ExtractionOptions"})
        valid = {"mode": "sampling", "segments": [{"startNs": 0, "endNs": 10}], "frameIntervalNs": 1, "imageFormat": "png"}
        options.validate(valid)
        for update in [{"frameIntervalNs": 0}, {"segments": []}, {"imageFormat": "gif"}, {"mode": "all_frames", "frameIntervalNs": 1}]:
            with self.subTest(update=update), self.assertRaises(ValidationError):
                options.validate({**valid, **update})

    def test_contracts_and_examples_are_validated_without_external_references(self):
        self.assertGreater(contracts.verify(ROOT / "docs/contracts"), 0)
        with self.assertRaises(ValueError):
            contracts.resolve({}, {"$ref": "https://example.invalid/schema"})
        document = yaml.safe_load((ROOT / "docs/contracts/extraction-coordination.openapi.yaml").read_text())
        bad = copy.deepcopy(document)
        bad["components"]["schemas"]["Problem"]["properties"]["status"] = {"type": "integer"}
        for example in bad["components"].get("examples", {}).values():
            if isinstance(example.get("value"), dict) and "status" in example["value"]:
                example["value"]["status"] = 599
        with self.assertRaises(ValueError):
            contracts.check_examples(bad)

    def test_workflow_cannot_omit_gate_dependency_or_use_mutable_action_tags(self):
        self.assertEqual(workflow.verify(ROOT / ".github/workflows/ci.yml"), 13)
        document = yaml.safe_load((ROOT / ".github/workflows/ci.yml").read_text())
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "ci.yml"
            bad = copy.deepcopy(document)
            bad["jobs"]["required-checks"]["needs"].remove("secrets")
            path.write_text(yaml.safe_dump(bad))
            with self.assertRaises(ValueError):
                workflow.verify(path)
            for update in [{"permissions": {"contents": "write"}}, {"permissions": {}}]:
                bad = copy.deepcopy(document)
                bad["jobs"]["build"].update(update)
                path.write_text(yaml.safe_dump(bad))
                with self.subTest(update=update), self.assertRaises(ValueError):
                    workflow.verify(path)
            bad = copy.deepcopy(document)
            bad["on"]["pull_request_target"] = {}
            path.write_text(yaml.safe_dump(bad))
            with self.assertRaises(ValueError):
                workflow.verify(path)
            bad = copy.deepcopy(document)
            bad["jobs"]["build"]["steps"][0]["uses"] = "actions/checkout@v6"
            path.write_text(yaml.safe_dump(bad))
            with self.assertRaises(ValueError):
                workflow.verify(path)


if __name__ == "__main__":
    unittest.main()
