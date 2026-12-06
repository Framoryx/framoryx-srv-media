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
        self.assertEqual(workflow.verify(ROOT / ".github/workflows/ci.yml"), 14)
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

    def test_workflow_requires_postgres_suite_and_its_coverage_evidence(self):
        document = yaml.safe_load((ROOT / ".github/workflows/ci.yml").read_text())
        required = document["jobs"]["required-checks"]
        self.assertIn("postgres-tests", required["needs"])
        self.assertIn("postgres-tests", json.loads(required["steps"][-1]["env"]["REQUIRED_JOBS"]))
        self.assertIn("postgres-tests", document["jobs"]["coverage"]["needs"])

        def without_postgres_job(bad):
            del bad["jobs"]["postgres-tests"]
            bad["jobs"]["required-checks"]["needs"].remove("postgres-tests")
            env = bad["jobs"]["required-checks"]["steps"][-1]["env"]
            env["REQUIRED_JOBS"] = json.dumps([name for name in json.loads(env["REQUIRED_JOBS"]) if name != "postgres-tests"])
            bad["jobs"]["coverage"]["needs"].remove("postgres-tests")

        def without_required_list_entry(bad):
            env = bad["jobs"]["required-checks"]["steps"][-1]["env"]
            env["REQUIRED_JOBS"] = json.dumps([name for name in json.loads(env["REQUIRED_JOBS"]) if name != "postgres-tests"])

        def without_coverage_dependency(bad):
            bad["jobs"]["coverage"]["needs"].remove("postgres-tests")

        def without_coverage_download(bad):
            bad["jobs"]["coverage"]["steps"] = [step for step in bad["jobs"]["coverage"]["steps"] if step.get("with", {}).get("name") != "integracao-postgres"]

        def with_download_outside_build(bad):
            for step in bad["jobs"]["coverage"]["steps"]:
                if step.get("with", {}).get("name") == "integracao-postgres":
                    step["with"]["path"] = "evidencias"

        def upload_step(bad):
            return next(step for step in bad["jobs"]["postgres-tests"]["steps"] if step.get("with", {}).get("name") == "integracao-postgres")

        def without_exec_evidence(bad):
            step = upload_step(bad)
            step["with"]["path"] = step["with"]["path"].replace("build/jacoco/postgresIntegrationTest.exec\n", "")

        def tolerating_missing_files(bad):
            upload_step(bad)["with"]["if-no-files-found"] = "warn"

        def uploading_only_on_success(bad):
            del upload_step(bad)["if"]

        def without_container_check(bad):
            bad["jobs"]["postgres-tests"]["steps"] = [step for step in bad["jobs"]["postgres-tests"]["steps"] if step.get("run") != "docker info"]

        def running_other_task(bad):
            for step in bad["jobs"]["postgres-tests"]["steps"]:
                if "postgresIntegrationTest" in str(step.get("run", "")):
                    step["run"] = "./gradlew test --no-daemon"

        def without_wrapper_dependency(bad):
            bad["jobs"]["postgres-tests"]["needs"].remove("wrapper-validation")

        mutations = [
            without_postgres_job,
            without_required_list_entry,
            without_coverage_dependency,
            without_coverage_download,
            with_download_outside_build,
            without_exec_evidence,
            tolerating_missing_files,
            uploading_only_on_success,
            without_container_check,
            running_other_task,
            without_wrapper_dependency,
        ]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "ci.yml"
            for mutate in mutations:
                bad = copy.deepcopy(document)
                mutate(bad)
                path.write_text(yaml.safe_dump(bad))
                with self.subTest(mutation=mutate.__name__), self.assertRaises(ValueError):
                    workflow.verify(path)

    def test_required_jobs_reject_postgres_suite_not_successful(self):
        names = json.loads(yaml.safe_load((ROOT / ".github/workflows/ci.yml").read_text())["jobs"]["required-checks"]["steps"][-1]["env"]["REQUIRED_JOBS"])
        self.assertEqual(len(names), 13)
        results = {name: {"result": "success"} for name in names}
        jobs.verify(results, names)
        for result in ["failure", "cancelled", "skipped", None]:
            with self.subTest(result=result), self.assertRaises(ValueError):
                jobs.verify({**results, "postgres-tests": {"result": result}}, names)
        missing = {name: value for name, value in results.items() if name != "postgres-tests"}
        with self.assertRaises(ValueError):
            jobs.verify(missing, names)


if __name__ == "__main__":
    unittest.main()
