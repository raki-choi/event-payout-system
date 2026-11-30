"""Exercises the real runner with controlled SQL, Gradle and evidence I/O."""
import importlib.util
import json
from pathlib import Path
import re
import sys
import tempfile
from types import SimpleNamespace
from unittest.mock import patch


runner_path = Path(__file__).resolve().parents[1] / "run-evidence-tests.py"
spec = importlib.util.spec_from_file_location("evidence_runner", runner_path)
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)

SELECTOR = "*EventPayoutSystemApplicationTests"
REQUIRED, _ = runner.expected_cases(["--tests", SELECTOR])
CASE = next(iter(REQUIRED))
SCENARIOS = {
    "success": ("passed", 0),
    "failure": ("failed", 1),
    "error": ("error", 1),
    "skipped": ("skipped", 1),
    "interrupted": ("interrupted", 130),
    "storage": ("passed", None),
    "missing-xml": ("incomplete", 1),
    "malformed-xml": ("incomplete", 1),
    "missing-case": ("incomplete", 1),
}


class ControlledServer:
    def __init__(self):
        self.schemas = set()
        self.accounts = set()
        self.guard_token = None

    def inspect(self):
        return {"uuid": "new-test-server"}

    def sql(self, text):
        if text.startswith("CREATE DATABASE "):
            for statement in text.splitlines():
                assert statement.startswith(("CREATE ", "INSERT ", "GRANT ")), statement.split()[0]
                if statement.startswith("CREATE DATABASE "):
                    self.schemas.add(statement.split()[2].rstrip(";"))
                elif statement.startswith("CREATE USER "):
                    self.accounts.add(statement.split()[2])
                elif statement.startswith("INSERT "):
                    self.guard_token = re.search(r"'([a-f0-9]{64})'", statement)[1]
            return ""
        if text.startswith("SELECT token FROM "):
            return self.guard_token
        assert text.startswith("SELECT COUNT(*) FROM performance_schema.threads")
        return "0"


def check(scenario):
    server = ControlledServer()

    def dump(schema, path):
        if scenario == "storage":
            raise OSError("Controlled evidence write failure")
        assert schema in server.schemas
        path.write_text("committed test evidence")

    def gradle(_command, env, log):
        if scenario == "interrupted":
            raise KeyboardInterrupt
        output = Path(env["PAYOUT_TEST_EVIDENCE_OUTPUT"])
        (output / "case-ids.txt").write_text(
            CASE + ("_other" if scenario == "missing-case" else "") + "\n")
        folder = output / "junit"
        folder.mkdir()
        if scenario == "missing-xml":
            return 0
        if scenario == "malformed-xml":
            (folder / "TEST-sample.xml").write_text("<testsuite")
            return 0
        tag = {"failure": "failure", "error": "error", "skipped": "skipped"}.get(scenario)
        child = f"<{tag}/>" if tag else ""
        (folder / "TEST-sample.xml").write_text(
            f'<testsuite tests="1" failures="{int(tag == "failure")}" errors="{int(tag == "error")}" '
            f'skipped="{int(tag == "skipped")}"><testcase>{child}</testcase></testsuite>')
        return 1 if scenario == "failure" else 0

    server.dump = dump
    with tempfile.TemporaryDirectory() as temp:
        output = Path(temp) / "evidence"
        args = SimpleNamespace(output=str(output), container=None, gradle=None)
        with patch.object(runner, "TestServer", return_value=server), patch.object(runner, "run_gradle", gradle):
            status = None
            try:
                status = runner.run_tests(args, ["--tests", SELECTOR])
            except OSError:
                assert scenario == "storage"
        manifest = json.loads((output / "lifecycle.json").read_text())
        outcome, expected_status = SCENARIOS[scenario]
        assert manifest["testOutcome"] == outcome, manifest
        assert status == expected_status
        assert len(server.schemas) == len(runner.GROUPS) + 1 and len(server.accounts) == len(runner.GROUPS)
        assert set(manifest["schemaByGroup"].values()) <= server.schemas
        if scenario == "storage":
            assert manifest["state"] == "retained-incomplete" and not manifest["evidenceComplete"]
        else:
            assert manifest["state"] == "retained"
            assert json.loads((output / "sha256.json").read_text())["tx4.sql"]
        if scenario == "missing-case":
            assert manifest["missingCases"] == [CASE]
        if scenario == "malformed-xml":
            assert "invalid-junit:TEST-sample.xml" in manifest["reportProblems"]


if __name__ == "__main__":
    check(sys.argv[1])
    if sys.argv[1] == "missing-xml":
        check("malformed-xml")
