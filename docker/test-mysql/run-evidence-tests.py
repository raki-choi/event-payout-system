#!/usr/bin/env python3
"""Provision one disposable evidence schema per test class, run Gradle and archive the schemas."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import xml.etree.ElementTree as ET


GROUPS = ("n01", "n02", "tx2", "tx3", "tx4", "probea", "probeb")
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
                                   "--databases", schema], output=output)


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def write_json(path, data):
    path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")


def run_tests(arguments, gradle_options):
    if "--tests" not in gradle_options and not os.environ.get("PAYOUT_TEST_CONTROL_PORT"):
        raise RuntimeError("Supply PAYOUT_TEST_CONTROL_PORT for the complete regression")
    output = Path(arguments.output).resolve()
    if output == REPO or REPO in output.parents:
        raise RuntimeError("Store test evidence outside the repository")
    output.mkdir(parents=True, exist_ok=False)
    run_id = secrets.token_hex(6)
    token = secrets.token_hex(32)
    password = secrets.token_hex(32)
    guard = "payout_ev_guard_" + run_id
    schemas = {group: "payout_evidence_" + run_id + "_" + group for group in GROUPS}
    users = {group: "payout_ev_" + run_id + "_" + group for group in GROUPS}
    server = TestServer(arguments)
    identity = server.inspect()
    manifest = {"runId": run_id, "createdAtUtc": datetime.now(timezone.utc).isoformat(),
                "baseSha": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=REPO, text=True).strip(),
                "container": arguments.container, "server": identity, "schemaByGroup": schemas,
                "userByGroup": users, "guardSchema": guard, "state": "provisioning"}
    manifest_path = output / "lifecycle.json"

    def record(state):
        manifest["state"] = state
        write_json(manifest_path, manifest)

    def verify_owner():
        if server.inspect() != identity or server.sql(f"SELECT token FROM {guard}.instance_identity") != token:
            raise RuntimeError("Evidence run ownership could not be verified")

    record("provisioning")
    try:
        # Fresh names use a generated hex ID and the fixed group list. Collision fails without reusing resources.
        statements = [
            f"CREATE DATABASE {guard};",
            f"CREATE TABLE {guard}.instance_identity (token CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY);",
            f"INSERT INTO {guard}.instance_identity VALUES ('{token}');",
        ]
        for group, schema in schemas.items():
            user = f"'{users[group]}'@'%'"
            statements += [
                f"CREATE DATABASE {schema};",
                f"CREATE USER {user} IDENTIFIED BY '{password}';",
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
            "PAYOUT_TEST_EVIDENCE_APP_PASSWORD": password,
            "PAYOUT_TEST_EVIDENCE_OUTPUT": str(output),
        }
        gradle = [arguments.gradle] if arguments.gradle else ["bash", str(REPO / "gradlew")]
        print(f"Evidence run {run_id}. Output {output}", flush=True)
        with (output / "gradle.log").open("w") as log:
            status = subprocess.run(gradle + ["--no-daemon", "test"] + gradle_options,
                                    cwd=REPO, env=env, stdout=log, stderr=subprocess.STDOUT).returncode
        manifest["gradleExit"] = status
        record("archiving")
        verify_owner()

        for group, schema in schemas.items():
            server.dump(schema, output / f"{group}.sql")
        reports = sorted((output / "junit").glob("TEST-*.xml"))
        test_count = sum(int(ET.parse(path).getroot().get("tests")) for path in reports)
        evidence = reports + [output / f"{group}.sql" for group in GROUPS] + [output / "gradle.log"]
        credentials = [token, password] + [os.environ[key] for key in (
            "PAYOUT_TEST_INSTANCE_TOKEN", "PAYOUT_TEST_APP_PASSWORD", "PAYOUT_TEST_OBSERVER_PASSWORD",
            "PAYOUT_TEST_MYSQL_ROOT_PASSWORD") if key in os.environ]
        for path in evidence:
            data = path.read_bytes()
            if any(value.encode() in data for value in credentials if value):
                raise RuntimeError("Test evidence contains credential material")
        checksums = {str(path.relative_to(output)): sha256(path) for path in evidence}
        checksum_path = output / "sha256.json"
        write_json(checksum_path, checksums)
        for name, digest in json.loads(checksum_path.read_text()).items():
            if sha256(output / name) != digest:
                raise RuntimeError("Evidence checksum verification failed")

        manifest["junitCases"] = test_count
        if status or not test_count:
            record("retained-after-failed-run")
            return status or 1

        verify_owner()
        account_names = ", ".join(f"'{user}'" for user in users.values())
        if server.sql(f"SELECT COUNT(*) FROM performance_schema.threads WHERE PROCESSLIST_USER IN ({account_names})") != "0":
            raise RuntimeError("Evidence connections are still open")

        # Retire only this run's verified resources. Leave any failed or interrupted run available for review.
        # Lock the disposable accounts first, then recheck so they cannot open a new connection during retirement.
        server.sql("\n".join(f"ALTER USER '{user}'@'%' ACCOUNT LOCK;" for user in users.values()))
        if server.sql(f"SELECT COUNT(*) FROM performance_schema.threads WHERE PROCESSLIST_USER IN ({account_names})") != "0":
            raise RuntimeError("Evidence connections appeared during retirement")
        verify_owner()
        record("retiring")
        server.sql("\n".join([f"DROP DATABASE {name};" for name in schemas.values()]
                             + [f"DROP USER '{name}'@'%';" for name in users.values()]
                             + [f"DROP DATABASE {guard};"]))
        db_names = ", ".join(f"'{name}'" for name in (*schemas.values(), guard))
        if (server.sql(f"SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name IN ({db_names})") != "0"
                or server.sql(f"SELECT COUNT(*) FROM mysql.user WHERE user IN ({account_names})") != "0"):
            raise RuntimeError("Evidence retirement was incomplete")
        record("retired")
        return 0
    except BaseException:
        record("retirement-incomplete" if manifest["state"] == "retiring" else "retained-after-interruption")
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
    try:
        return run_tests(args, options[1:])
    except (RuntimeError, subprocess.CalledProcessError, OSError, KeyError) as failure:
        # SQL containing credentials is passed on stdin. Keep server/client command details out of errors.
        print(f"Evidence run stopped ({type(failure).__name__}). See the evidence directory.", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
