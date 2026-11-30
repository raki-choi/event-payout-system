#!/usr/bin/env python3
"""Run Gradle against fresh test schemas and preserve the resulting evidence and databases."""

import argparse
from collections import Counter
from datetime import datetime, timezone
from fnmatch import fnmatchcase
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import signal
import subprocess
import sys
import xml.etree.ElementTree as ET


GROUPS = ("ordinary", "transfer", "tx1", "tx2", "tx3", "tx4", "safety", "probea", "probeb")
REPO = Path(__file__).resolve().parents[2]
PRIVILEGES = "SELECT, INSERT, UPDATE, DELETE, CREATE, REFERENCES, INDEX, ALTER"
IMAGE = "mysql:8.4.13.1@sha256:8c233bad33d520a7aae1c1e619c3a9775f4a1ba2d463d692fada04ec7f40be00"


class TestServer:
    def __init__(self, arguments):
        self.arguments = arguments

    def run(self, client, options, statement=None, output=subprocess.PIPE):
        env = os.environ.copy()
        if self.arguments.container:
            command = ["docker", "exec", "-i", self.arguments.container, "sh", "-c",
                       'export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"; exec "$@"', "test-mysql",
                       client, "--no-defaults", "--protocol=SOCKET", "-uroot"]
        else:
            env["MYSQL_PWD"] = env["PAYOUT_TEST_MYSQL_ROOT_PASSWORD"]
            executable = Path(self.arguments.mysql_bin) / client if self.arguments.mysql_bin else client
            command = [str(executable), "--no-defaults", "--protocol=SOCKET",
                       "--socket=" + self.arguments.socket, "-uroot"]
        return subprocess.run(command + options, input=statement, stdout=output, text=True,
                              env=env, check=True).stdout

    def sql(self, statement):
        return self.run("mysql", ["--batch", "--raw", "--skip-column-names"], statement).strip()

    def inspect(self):
        identity = self.sql("""SELECT @@server_uuid, @@version_with_update, @@datadir,
                              @@pid_file, @@port, @@partial_revokes""").split("\t")
        token = os.environ["PAYOUT_TEST_INSTANCE_TOKEN"]
        if (len(identity) != 6 or identity[1] != "8.4.13.1" or identity[5] != "1"
                or not re.fullmatch("[a-f0-9]{64}", token)
                or self.sql("SELECT token FROM event_payout_test_guard.instance_identity") != token):
            raise RuntimeError("Expected the guarded MySQL 8.4.13.1 test instance")
        if self.arguments.container:
            image = subprocess.check_output(["docker", "inspect", "-f", "{{.Config.Image}}",
                                             self.arguments.container], text=True).strip()
            published = subprocess.check_output(["docker", "port", self.arguments.container, "3306/tcp"],
                                                text=True).splitlines()
            if image != IMAGE or published != ["127.0.0.1:3308"] or identity[4] != "3306":
                raise RuntimeError("Expected the pinned primary test container at 127.0.0.1:3308")
            prefix = ["docker", "exec", self.arguments.container, "sh", "-c",
                      'export MYSQL_PWD="$PAYOUT_TEST_APP_PASSWORD"; exec "$@"', "test-mysql", "mysql"]
            port = "3306"
            env = os.environ
        else:
            if identity[4] != "3308":
                raise RuntimeError("The evidence admin socket must belong to the primary test port")
            client = Path(self.arguments.mysql_bin) / "mysql" if self.arguments.mysql_bin else "mysql"
            prefix = [str(client)]
            port = "3308"
            env = os.environ | {"MYSQL_PWD": os.environ["PAYOUT_TEST_APP_PASSWORD"]}
        direct_uuid = subprocess.check_output(prefix + ["--no-defaults", "--protocol=TCP", "-h127.0.0.1",
            "-P" + port, "-upayout_test_app", "-Devent_payout_test", "--batch", "--skip-column-names",
            "-e", "SELECT @@server_uuid"], env=env, text=True).strip()
        if direct_uuid != identity[0]:
            raise RuntimeError("Administrative and ordinary JDBC server UUIDs differ")
        return dict(zip(("uuid", "version", "datadir", "pidFile", "port", "partialRevokes"), identity))

    def dump(self, schema, path):
        with path.open("w") as output:
            self.run("mysqldump", ["--single-transaction", "--skip-lock-tables", "--no-tablespaces",
                                   "--set-gtid-purged=OFF", "--hex-blob", "--order-by-primary",
                                   "--skip-add-drop-table", "--databases", schema], output=output)


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def write_json(path, data):
    path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")


def expected_cases(options):
    approved = Path(__file__).with_name("required-test-cases.txt").read_text().splitlines()
    if not approved or len(set(approved)) != len(approved):
        raise RuntimeError("The approved test inventory is empty or contains duplicates")
    filters = []
    for index, option in enumerate(options):
        if option == "--tests":
            filters.append(options[index + 1])
        elif option.startswith("--tests="):
            filters.append(option.split("=", 1)[1])
    if not filters:
        return set(approved), False

    def matches(case, pattern):
        class_name, method = case.split("#", 1)
        simple_name = class_name.rsplit(".", 1)[-1]
        method_name = method.split("[", 1)[0]
        return any(fnmatchcase(candidate, pattern) for cls in (class_name, simple_name)
                   for candidate in (cls.split("$", 1)[0], cls,
                                     f"{cls}.{method_name}", f"{cls}.{method}"))

    selected = set()
    for pattern in filters:
        matches_for_filter = {case for case in approved if matches(case, pattern)}
        if not matches_for_filter:
            raise RuntimeError("A test filter matched no approved test cases")
        selected.update(matches_for_filter)
    return selected, True


def read_result(output, required, status):
    reports = sorted((output / "junit").glob("TEST-*.xml"))
    totals = Counter({key: 0 for key in ("tests", "failures", "errors", "skipped")})
    problems = []
    if not reports:
        problems.append("missing-junit")
    for report in reports:
        try:
            suite = ET.parse(report).getroot()
            counts = {}
            for key in totals:
                counts[key] = int(suite.attrib[key])
            cases = suite.findall("testcase")
            if (suite.tag != "testsuite" or counts["tests"] != len(cases)
                    or any(counts[key] != sum(case.find(tag) is not None for case in cases)
                           for key, tag in (("failures", "failure"), ("errors", "error"), ("skipped", "skipped")))):
                raise ValueError("Inconsistent test suite")
            totals.update(counts)
        except (ET.ParseError, KeyError, ValueError, OSError):
            problems.append(f"invalid-junit:{report.name}")

    identities_path = output / "case-ids.txt"
    cases = Counter(identities_path.read_text().splitlines()) if identities_path.is_file() else Counter()
    missing = sorted(required - cases.keys())
    unexpected = sorted(cases.keys() - required)
    repeated = sorted(case for case, count in cases.items() if count != 1)
    if cases.total() != totals["tests"]:
        problems.append("junit-case-count-mismatch")
    if missing:
        problems.append("missing-required-cases")
    if unexpected:
        problems.append("unexpected-cases")
    if repeated:
        problems.append("repeated-cases")

    if status is None:
        outcome = "interrupted"
    elif totals["errors"]:
        outcome = "error"
    elif status or totals["failures"]:
        outcome = "failed"
    elif totals["skipped"]:
        outcome = "skipped"
    elif problems:
        outcome = "incomplete"
    else:
        outcome = "passed"
    return reports, {"gradleExit": status, "testOutcome": outcome, "junit": dict(totals),
                     "expectedCases": len(required), "observedCases": cases.total(),
                     "missingCases": missing, "unexpectedCases": unexpected,
                     "repeatedCases": repeated, "reportProblems": problems}


def run_gradle(command, env, log):
    posix = os.name == "posix"
    with subprocess.Popen(command, cwd=REPO, env=env, stdout=log, stderr=subprocess.STDOUT,
                          start_new_session=posix) as child:
        try:
            return child.wait()
        except KeyboardInterrupt:
            if child.poll() is None:
                if posix:
                    os.killpg(child.pid, signal.SIGTERM)
                else:
                    child.terminate()
                try:
                    child.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    if posix:
                        os.killpg(child.pid, signal.SIGKILL)
                    else:
                        child.kill()
                    child.wait()
            raise


def run_tests(arguments, gradle_options):
    required, filtered = expected_cases(gradle_options)
    if not filtered and not os.environ.get("PAYOUT_TEST_CONTROL_PORT"):
        raise RuntimeError("Supply PAYOUT_TEST_CONTROL_PORT for the complete regression")
    output = Path(arguments.output).resolve()
    if output == REPO or REPO in output.parents:
        raise RuntimeError("Store test evidence outside the repository")
    output.mkdir(parents=True, exist_ok=False)
    run_id = secrets.token_hex(6)
    token = secrets.token_hex(32)
    passwords = {group: secrets.token_hex(32) for group in GROUPS}
    guard = "payout_ev_guard_" + run_id
    schemas = {group: "payout_evidence_" + run_id + "_" + group for group in GROUPS}
    users = {group: "payout_ev_" + run_id + "_" + group for group in GROUPS}
    server = TestServer(arguments)
    identity = server.inspect()
    manifest = {"runId": run_id, "createdAtUtc": datetime.now(timezone.utc).isoformat(),
                "baseSha": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=REPO, text=True).strip(),
                "container": arguments.container, "server": identity, "scope": "filtered" if filtered else "full",
                "schemaByGroup": schemas, "userByGroup": users, "guardSchema": guard}
    manifest_path = output / "lifecycle.json"

    def record(state):
        manifest["state"] = state
        temporary = manifest_path.with_suffix(".tmp")
        write_json(temporary, manifest)
        temporary.replace(manifest_path)

    def verify_owner():
        if server.inspect() != identity or server.sql(f"SELECT token FROM {guard}.instance_identity") != token:
            raise RuntimeError("Evidence run ownership could not be verified")

    record("provisioning")
    try:
        statements = [
            f"CREATE DATABASE {guard};",
            f"CREATE TABLE {guard}.instance_identity (token CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY);",
            f"INSERT INTO {guard}.instance_identity VALUES ('{token}');",
        ]
        for group, schema in schemas.items():
            user = f"'{users[group]}'@'%'"
            statements += [
                f"CREATE DATABASE {schema};",
                f"CREATE USER {user} IDENTIFIED BY '{passwords[group]}';",
                f"GRANT {PRIVILEGES} ON {schema}.* TO {user};",
                f"GRANT SELECT ON {guard}.instance_identity TO {user};",
            ]
        server.sql("\n".join(statements))
        verify_owner()
        record("running")
        env = os.environ | {
            "PAYOUT_TEST_EVIDENCE_RUN_ID": run_id,
            "PAYOUT_TEST_EVIDENCE_SERVER_UUID": identity["uuid"],
            "PAYOUT_TEST_EVIDENCE_TOKEN": token,
            "PAYOUT_TEST_EVIDENCE_OUTPUT": str(output),
        } | {f"PAYOUT_TEST_EVIDENCE_PASSWORD_{group.upper()}": password
             for group, password in passwords.items()}
        gradle = [arguments.gradle] if arguments.gradle else ["bash", str(REPO / "gradlew")]
        print(f"Evidence run {run_id}. Output {output}", flush=True)
        status = None
        with (output / "gradle.log").open("w") as log:
            try:
                status = run_gradle(gradle + ["--no-daemon", "test"] + gradle_options, env, log)
            except KeyboardInterrupt:
                manifest["testOutcome"] = "interrupted"

        reports, result = read_result(output, required, status)
        manifest.update(result)
        record("archiving")
        verify_owner()
        names = ", ".join(f"'{user}'" for user in users.values())
        open_connections = int(server.sql(f"SELECT COUNT(*) FROM performance_schema.threads "
                                          f"WHERE PROCESSLIST_USER IN ({names})"))
        manifest["openEvidenceConnections"] = open_connections
        if open_connections:
            raise RuntimeError("Evidence connections are still open")

        dumps = []
        for group, schema in schemas.items():
            path = output / f"{group}.sql"
            server.dump(schema, path)
            dumps.append(path)

        evidence = reports + dumps + [output / "gradle.log"]
        if (output / "case-ids.txt").is_file():
            evidence.append(output / "case-ids.txt")
        credentials = [token, *passwords.values()] + [os.environ[key] for key in (
            "PAYOUT_TEST_INSTANCE_TOKEN", "PAYOUT_TEST_APP_PASSWORD", "PAYOUT_TEST_OBSERVER_PASSWORD",
            "PAYOUT_TEST_MYSQL_ROOT_PASSWORD") if key in os.environ]
        checksums = {}
        for path in evidence:
            data = path.read_bytes()
            if any(value.encode() in data for value in credentials if value):
                raise RuntimeError("Test evidence contains credential material")
            checksums[str(path.relative_to(output))] = hashlib.sha256(data).hexdigest()
        checksum_path = output / "sha256.json"
        write_json(checksum_path, checksums)
        for name, digest in json.loads(checksum_path.read_text()).items():
            if sha256(output / name) != digest:
                raise RuntimeError("Evidence checksum verification failed")
        manifest["evidenceComplete"] = bool(reports) and not any(
            problem.startswith("invalid-junit:") for problem in result["reportProblems"])
        record("retained")
        if status is None:
            return 130
        return status or int(manifest["testOutcome"] != "passed")
    except (KeyboardInterrupt, Exception) as failure:
        manifest["evidenceComplete"] = False
        manifest["evidenceError"] = type(failure).__name__
        if isinstance(failure, KeyboardInterrupt):
            manifest["testOutcome"] = "interrupted"
        record("retained-incomplete")
        raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    admin = parser.add_mutually_exclusive_group(required=True)
    admin.add_argument("--container", help="explicit container for the guarded test MySQL")
    admin.add_argument("--socket", help="explicit local admin socket for the guarded test MySQL")
    parser.add_argument("--mysql-bin", help="directory holding mysql and mysqldump for a local admin socket")
    parser.add_argument("--output", required=True, help="fresh evidence output directory outside the repo")
    parser.add_argument("--gradle", help="optional path to the pinned Gradle executable")
    args, options = parser.parse_known_args()
    if options and options[0] != "--":
        parser.error("Pass Gradle filters after --")
    if args.socket and not Path(args.socket).is_socket():
        parser.error("The specified MySQL admin socket must exist")
    os.umask(0o077)
    def interrupted(_signal, _frame):
        raise KeyboardInterrupt

    signal.signal(signal.SIGTERM, interrupted)
    try:
        return run_tests(args, options[1:])
    except KeyboardInterrupt:
        return 130
    except (RuntimeError, subprocess.CalledProcessError, OSError, KeyError, IndexError, ValueError) as failure:
        # SQL containing credentials is passed on stdin. Keep server/client command details out of errors.
        print(f"Evidence run stopped ({type(failure).__name__}). See the evidence directory.", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
