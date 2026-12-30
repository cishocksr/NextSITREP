"""Isolated T19 drill. No external database URL, persistent mount or real account."""
import base64
from contextlib import contextmanager
from http.cookiejar import CookieJar
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile
import time
from urllib.request import build_opener, HTTPCookieProcessor, ProxyHandler, Request

ROOT = Path(__file__).resolve().parents[2]
DB = ROOT / "scripts/database"
JAR = ROOT / "backend/target/backend-0.0.1-SNAPSHOT.jar"
JAVA = Path(os.environ["JAVA_HOME"]) / "bin/java"
IMAGE = re.search(r"^image=(postgres:15-alpine@sha256:[a-f0-9]{64})$",
                  (ROOT / "scripts/ci/test-postgresql.sh").read_text(), re.M)[1]
PGDATA = "/var/lib/postgresql/data"
SAVED = "/api/v1/resources/saved"
CANARIES = []


def secret():
    value = secrets.token_hex(24)
    CANARIES.append(value)
    return value


def check(condition, label):
    if not condition:
        raise RuntimeError(label)


def redacted(output):
    check(not any(value in output for value in CANARIES), "sensitive value in captured output")


def run(*args, data="", env=None, rejection=None):
    result = subprocess.run(args, input=data, capture_output=True, text=True, env=env, timeout=90)
    redacted(result.stderr)
    if rejection:
        check(result.returncode == 1 and rejection in result.stderr, "unexpected rejection: " + rejection)
        print("Denied:", rejection)
    else:
        check(result.returncode == 0, str(args[0]) + " failed")
    return result.stdout.strip()


def tool(*args, **kwargs):
    output = run(sys.executable, DB / "recovery.py", *args, **kwargs)
    redacted(output)
    return output


class Cluster:
    def __init__(self, name):
        self.name = name
        self.migration = secret()
        self.runtime = secret()

    def sql(self, sql):
        return run("docker", "exec", "-i", self.cid, "psql", "-XAtq", "-v", "ON_ERROR_STOP=1",
                   "-U", "drill_admin", "-d", self.name, data=sql)

    def password(self, role, value):
        run("docker", "exec", "-i", self.cid, "psql", "-Xq", "-v", "ON_ERROR_STOP=1",
            "-U", "drill_admin", "-d", self.name, "-c", "\\password nextsitrep_" + role,
            data=value + "\n" + value + "\n")

    def options(self, role, password):
        path = Path(self.name + "-" + role + ".pass")
        path.write_text(f"127.0.0.1:{self.port}:{self.name}:nextsitrep_{role}:{password}\n")
        return ["--database", self.name, "--port", self.port, "--passfile", path]

    def migrate(self):
        output = run(JAVA, "-Dloader.main=com.veteransconnect.config.DatabaseMigration",
                     "-cp", JAR, "org.springframework.boot.loader.launch.PropertiesLauncher",
                     data=self.migration + "\n", env={"SPRING_DATASOURCE_URL": self.url})
        redacted(output)

    def constraints(self):
        # PG15 can move the varchar[] -> text[] cast onto each array element
        # when reparsing the V2 CHECK. Accept only these two precise renderings.
        labels = ("ARMY", "NAVY", "AIR_FORCE", "MARINE_CORPS", "COAST_GUARD", "SPACE_FORCE")
        literals = [f"'{label}'::character varying" for label in labels]
        array = "(ARRAY[" + ", ".join(literals) + "])::text[]"
        elements = "ARRAY[" + ", ".join(f"({item})::text" for item in literals) + "]"
        definitions = self.sql("SELECT conname,convalidated,pg_get_constraintdef(oid) FROM pg_constraint "
                               "WHERE connamespace='public'::regnamespace ORDER BY 1")
        prefix = "users_branch_of_service_check|t|CHECK (((branch_of_service)::text = ANY ("
        normalized = definitions.replace(prefix + elements + ")))", prefix + array + ")))")
        check(prefix + array + ")))" in normalized.splitlines(), "unexpected branch constraint")
        self.sql("""
            BEGIN;
            DO $$
            BEGIN
                UPDATE users SET branch_of_service='MARINES';
                RAISE EXCEPTION 'legacy value accepted';
            EXCEPTION WHEN check_violation THEN
                IF SQLERRM NOT LIKE '%users_branch_of_service_check%' THEN RAISE; END IF;
            END $$;
            ROLLBACK;
        """)
        return normalized

    def snapshot(self):
        # Keep complete rows in memory only. Stable order includes timestamps and history checksums.
        tables = ("users", "saved_resources", "flyway_schema_history")
        return [self.sql(f"SELECT row_to_json(t) FROM {t} t ORDER BY " +
                         ("installed_rank" if t == tables[2] else "id")) for t in tables] + [
            self.sql("SELECT tablename,indexname,indexdef FROM pg_indexes WHERE schemaname='public' ORDER BY 2"),
            self.constraints()]


@contextmanager
def cluster(name):
    db = Cluster(name)
    db.cid = run("docker", "run", "--detach", "--rm", "--tmpfs", PGDATA + ":rw,size=256m",
                 "-p", "127.0.0.1::5432", "-e", "POSTGRES_USER=drill_admin", "-e", "POSTGRES_DB=" + name,
                 "-e", "POSTGRES_PASSWORD", IMAGE, env=dict(os.environ, POSTGRES_PASSWORD=secret()))
    check(re.fullmatch("[0-9a-f]{64}", db.cid), "unexpected container id")
    try:
        for _ in range(60):
            if subprocess.run(["docker", "exec", db.cid, "pg_isready", "-q", "-h", "127.0.0.1",
                               "-U", "drill_admin", "-d", name]).returncode == 0:
                break
            time.sleep(1)
        else:
            raise RuntimeError("database readiness timeout")
        endpoint = run("docker", "port", db.cid, "5432/tcp")
        check(re.fullmatch(r"127\.0\.0\.1:\d+", endpoint), "non-loopback listener")
        db.port = endpoint.split(":")[1]
        db.url = "jdbc:postgresql://" + endpoint + "/" + name
        print(name, db.sql("SHOW server_version"))
        db.sql((DB / "roles.sql").read_text())
        db.sql((DB / "provision.sql").read_text())
        db.password("migrator", db.migration)
        db.password("runtime", db.runtime)
        yield db
        redacted(run("docker", "logs", db.cid))
    finally:
        run("docker", "stop", "-t", "10", db.cid)
        check(not run("docker", "ps", "-aq", "--filter", "id=" + db.cid), "cleanup failed")
        print(name, "removed")


@contextmanager
def application(db):
    jwt = base64.b64encode(secrets.token_bytes(32)).decode()
    CANARIES.append(jwt)
    env = dict(SPRING_DATASOURCE_URL=db.url, SPRING_DATASOURCE_USERNAME="nextsitrep_runtime",
               SPRING_DATASOURCE_PASSWORD=db.runtime, SPRING_PROFILES_ACTIVE="local",
               JWT_SECRET=jwt, VA_API_KEY=secret(), SERVER_ADDRESS="127.0.0.1", SERVER_PORT="0")
    with tempfile.TemporaryFile() as log:
        app = subprocess.Popen([JAVA, "-jar", JAR], env=env, stdin=subprocess.DEVNULL,
                               stdout=log, stderr=subprocess.STDOUT)
        try:
            for _ in range(120):
                text = os.pread(log.fileno(), 2_000_000, 0).decode(errors="replace")
                match = re.search("Tomcat started on port ([0-9]+)", text)
                if match and "Started VeteransConnectApplication" in text:
                    break
                check(app.poll() is None, "application startup failed")
                time.sleep(.5)
            else:
                raise RuntimeError("startup timeout")
            origin = "http://127.0.0.1:" + match[1]
            check(session(origin)("/actuator/health")["status"] == "UP", "health failed")
            yield origin
        finally:
            app.terminate()
            try:
                app.wait(timeout=20)
            except subprocess.TimeoutExpired:
                app.kill()
                app.wait()
            log.seek(0)
            redacted(log.read().decode(errors="replace"))


def session(origin):
    cookies = CookieJar()
    client = build_opener(ProxyHandler({}), HTTPCookieProcessor(cookies))

    def request(path, body=None, expected=200):
        req = Request(origin + path)
        if body is not None:
            request("/api/v1/auth/csrf", expected=204)
            req.add_header("X-XSRF-TOKEN", next(c.value for c in cookies if c.name == "XSRF-TOKEN"))
            req.add_header("Content-Type", "application/json")
            req.data = json.dumps(body).encode()
        with client.open(req, timeout=10) as res:
            check(res.status == expected, "unexpected HTTP status")
            return json.loads(res.read() or b"null")
    return request


def drill():
    check(JAR.is_file() and 'version "21.' in subprocess.run(
        [JAVA, "-version"], capture_output=True, text=True).stderr, "require the reviewed JAR and Java 21")
    guard = (DB / "require-pgdata.sh").read_text()
    run("docker", "run", "--rm", "-i", "--tmpfs", PGDATA, "--entrypoint", "sh", IMAGE,
        "-s", data=guard, rejection="Refusing PostgreSQL startup")
    run("openssl", "req", "-x509", "-newkey", "rsa:3072", "-nodes", "-days", "1",
        "-keyout", "private.pem", "-out", "recipient.pem", "-subj", "/CN=T19")
    users = [dict(email=f"fixture{i}@example.test", password=secret()) for i in range(2)]
    saved = []
    with cluster("source_t19") as source:
        # Exercise the valid mount path without starting a second server.
        run("docker", "exec", "-i", source.cid, "sh", "-ec",
            'mkdir /tmp/check && printf "#!/bin/sh\nexit 0\n" >/tmp/check/docker-entrypoint.sh && chmod 700 /tmp/check/docker-entrypoint.sh && PATH=/tmp/check:$PATH sh -s',
            data=guard)
        source.migrate()
        source.sql((DB / "backup-role.sql").read_text())
        password = secret()
        source.password("backup", password)
        with application(source) as origin:
            for i, user in enumerate(users):
                client = session(origin)
                client("/api/v1/auth/register", dict(user, firstName="Synthetic", lastName="Tester",
                                                     branchOfService="ARMY", zipCode="12345"), 201)
                saved.append(client(SAVED, dict(externalId="fixture", sourceApi="synthetic",
                                                name="Fixture", category="HEALTHCARE", notes=secret()), 201))
        snapshot = source.snapshot()
        check(all(len(rows.splitlines()) == 2 for rows in snapshot[:3]), "source counts")
        backup = ["backup", "--directory", ".", "--certificate", "recipient.pem"]
        tool(*backup, *source.options("backup", secret()), rejection="psql failed")
        check(not list(Path.cwd().glob("*.cms")), "invalid backup published")
        filename, digest = tool(*backup, *source.options("backup", password)).split()
        archive = Path(filename)
        check(archive.stat().st_mode & 0o777 == 0o600, "archive permissions")
        print("Encrypted archive bytes:", archive.stat().st_size)
        verify = ["--archive", archive, "--sha256", digest, "--key", "private.pem",
                  "--certificate", "recipient.pem"]
        tool("verify", *verify)
        damaged = Path("corrupt.cms")
        damaged.write_bytes(archive.read_bytes()[:-16])
        tool("verify", "--archive", damaged, *verify[2:], rejection="archive digest mismatch")
        tool("restore", *verify, *source.options("migrator", source.migration),
             "--confirm", source.name, rejection="unsafe restore target")

    # Source has been removed. The clock includes fresh target bootstrap and API verification.
    start = time.monotonic()
    with cluster("recovery_t19") as target:
        restore = ["restore", *verify, *target.options("migrator", target.migration),
                   "--confirm", target.name]
        rejected = "database identity, privileges or inventory rejected"
        tool(*restore, rejection=rejected)
        target.sql("COMMENT ON DATABASE recovery_t19 IS 'T19 isolated restore: recovery_t19'")
        before = time.monotonic()
        tool(*restore)
        print("Restore command seconds:", round(time.monotonic() - before, 2))
        check(target.snapshot() == snapshot, "restored rows, indexes, constraints or history differ")
        tool(*restore, rejection=rejected)
        target.migrate()  # Validate history and reapply only reviewed T15 grants.
        check(target.sql("""
            SELECT count(*)=3 AND bool_and(tableowner='nextsitrep_migrator')
            FROM pg_tables WHERE schemaname='public';
            SELECT pg_get_userbyid(datdba)='drill_admin' FROM pg_database WHERE datname=current_database();
            SELECT NOT has_schema_privilege('nextsitrep_runtime','public','CREATE')
              AND NOT has_database_privilege('nextsitrep_runtime',current_database(),'CREATE,TEMP')
              AND NOT has_table_privilege('nextsitrep_runtime','flyway_schema_history','INSERT,UPDATE,DELETE,TRUNCATE')
              AND NOT has_column_privilege('nextsitrep_runtime','saved_resources','user_id','UPDATE')
              AND has_column_privilege('nextsitrep_runtime','saved_resources','notes','UPDATE')
              AND has_column_privilege('nextsitrep_runtime','saved_resources','updated_at','UPDATE')
              AND has_table_privilege('nextsitrep_runtime','users','INSERT')
              AND has_table_privilege('nextsitrep_runtime','saved_resources','DELETE')
              AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname='nextsitrep_backup');
        """) == "t\nt\nt", "unexpected owners or grants")
        with application(target) as origin:
            for i, user in enumerate(users):
                client = session(origin)
                client("/api/v1/auth/login", user)
                check(client(SAVED) == [saved[i]], "restored account isolation or persistence")
            check(target.snapshot() == snapshot, "runtime changed restored data")
            print("Recovery through two authenticated reads, seconds:", round(time.monotonic() - start, 2))
    print("Source and restored data, history, constraints, indexes, owners and runtime checks passed")


if __name__ == "__main__":
    os.umask(0o077)
    with tempfile.TemporaryDirectory(prefix="t19-") as work:
        os.chdir(work)
        try:
            drill()
        finally:
            os.chdir(ROOT)
    print("Temporary artifacts removed")
