"""Isolated T18/T19 drill. No external database URL, persistent mount or real account."""
import base64
from contextlib import contextmanager
from http.cookiejar import CookieJar
import json
import os
from pathlib import Path
import re
import secrets
import ssl
import subprocess
import sys
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import HTTPSHandler, build_opener, HTTPCookieProcessor, ProxyHandler, Request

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
        check(result.returncode == 1 and rejection in result.stderr + result.stdout,
              "unexpected rejection: " + rejection + " " + str(re.findall(r"[a-zA-Z]+Exception", result.stderr)[-5:]))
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
        return run("docker", "exec", "-i", "-u", "postgres", self.cid, "psql", "-XAtq", "-v", "ON_ERROR_STOP=1",
                   "-U", "postgres", "-d", self.name, data=sql)

    def password(self, role, value):
        run("docker", "exec", "-i", "-u", "postgres", self.cid, "psql", "-Xq", "-v", "ON_ERROR_STOP=1",
            "-U", "postgres", "-d", self.name, "-c", "\\password nextsitrep_" + role,
            data=value + "\n" + value + "\n")

    def options(self, role, password):
        path = Path(self.name + "-" + role + ".pass")
        path.write_text(f"localhost:{self.port}:{self.name}:nextsitrep_{role}:{password}\n")
        return ["--database", self.name, "--port", self.port, "--passfile", path,
                "--db-host", "localhost", "--db-ca", "ca.crt"]

    def migrate(self, url=None, rejection=None):
        output = run(JAVA, "-Dloader.main=com.veteransconnect.config.DatabaseMigration",
                     "-cp", JAR, "org.springframework.boot.loader.launch.PropertiesLauncher",
                     data=self.migration + "\n", env={"SPRING_DATASOURCE_URL": url or self.url},
                     rejection=rejection)
        redacted(output)

    def probe(self, sql, rejection, **options):
        env = dict(PATH=os.environ["PATH"], PGHOSTADDR="127.0.0.1", PGHOST="localhost",
                   PGPORT=self.port, PGDATABASE=self.name, PGUSER="nextsitrep_runtime",
                   PGSSLMODE="verify-full", PGSSLROOTCERT=str(Path("ca.crt").resolve()),
                   PGPASSFILE=str(self.options("runtime", self.runtime)[5].resolve()))
        env.update(options)
        result = subprocess.run(["psql", "-XwAtq", "-v", "ON_ERROR_STOP=1", "-c", sql],
                                capture_output=True, text=True, env=env, timeout=10)
        redacted(result.stdout + result.stderr)
        check(result.returncode != 0 and rejection in result.stderr, "expected " + rejection)
        print("Denied:", rejection)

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
    # Bootstrap only this fresh tmpfs, then use the deployment guard and HBA unchanged.
    bootstrap = r"""
        until test -f /run/nextsitrep/ready; do sleep 0.2; done
        chown postgres:postgres "$PGDATA" /run/nextsitrep/pg/server.key
        chmod 600 /run/nextsitrep/pg/server.key
        exec su -s /bin/sh postgres -c '
            set -e
            initdb --auth-local=peer --auth-host=scram-sha-256 --encoding=UTF8 --locale=C
            printf "listen_addresses = \\047*\\047\\n" >> "$PGDATA/postgresql.conf"
            exec sh /opt/nextsitrep/require-pgdata.sh
        '
    """
    db.cid = run("docker", "run", "--detach", "--rm", "--tmpfs", PGDATA + ":rw,size=256m",
                 "--tmpfs", "/run/nextsitrep", "-p", "127.0.0.1::5432", "--entrypoint", "sh",
                 IMAGE, "-ec", bootstrap)
    check(re.fullmatch("[0-9a-f]{64}", db.cid), "unexpected container id")
    try:
        run("docker", "exec", db.cid, "mkdir", "-p", "/run/nextsitrep/pg", "/opt/nextsitrep")
        # Write directly into the live tmpfs. Docker cp may resolve the underlying layer.
        for f in ("server.crt", "server.key"):
            with open(f, "rb") as material:
                subprocess.run(["docker", "exec", "-i", db.cid, "sh", "-ec",
                                'umask 077; cat > "/run/nextsitrep/pg/$1"', "sh", f],
                               stdin=material, check=True, timeout=15)
        for f in ("require-pgdata.sh", "pg_hba.conf"):
            run("docker", "exec", "-i", db.cid, "sh", "-ec", 'cat > "/opt/nextsitrep/$1"',
                "sh", f, data=(DB / f).read_text())
        run("docker", "exec", db.cid, "chmod", "644", "/run/nextsitrep/pg/server.crt")
        run("docker", "exec", db.cid, "touch", "/run/nextsitrep/ready")
        for _ in range(60):
            if subprocess.run(["docker", "exec", "-u", "postgres", db.cid, "pg_isready", "-q",
                               "-U", "postgres", "-d", "postgres"], capture_output=True).returncode == 0:
                break
            time.sleep(1)
        else:
            raise RuntimeError("database readiness timeout")
        endpoint = run("docker", "port", db.cid, "5432/tcp")
        check(re.fullmatch(r"127\.0\.0\.1:\d+", endpoint), "non-loopback listener")
        db.port = endpoint.split(":")[1]
        run("docker", "exec", "-u", "postgres", db.cid, "createdb", name)
        db.url = (f"jdbc:postgresql://localhost:{db.port}/{name}?sslmode=verify-full"
                  f"&sslrootcert={Path('ca.crt').resolve()}")
        check(db.sql("SHOW ssl") == "on", "server TLS disabled")
        print(name, db.sql("SHOW server_version"))
        db.sql((DB / "roles.sql").read_text())
        db.sql((DB / "provision.sql").read_text())
        db.password("migrator", db.migration)
        db.password("runtime", db.runtime)
        yield db
        redacted(run("docker", "logs", db.cid))
    finally:
        if run("docker", "ps", "-q", "--filter", "id=" + db.cid):
            run("docker", "stop", "-t", "10", db.cid)
        check(not run("docker", "ps", "-aq", "--filter", "id=" + db.cid), "cleanup failed")
        print(name, "removed")


def certificates(days="1", database_san="DNS:localhost"):
    run("openssl", "req", "-new", "-x509", "-newkey", "rsa:3072", "-nodes", "-days", days,
        "-keyout", "ca.key", "-out", "ca.crt", "-subj", "/CN=DrillCA",
        "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "subjectKeyIdentifier=hash",
        "-addext", "keyUsage=critical,keyCertSign,cRLSign")
    for name, san in (("server", database_san), ("web", "IP:127.0.0.1")):
        run("openssl", "req", "-new", "-newkey", "rsa:2048", "-nodes", "-keyout", name + ".key",
            "-out", name + ".csr", "-subj", "/CN=" + name)
        Path("extensions").write_text("basicConstraints=critical,CA:FALSE\nsubjectKeyIdentifier=hash\n"
                                      "authorityKeyIdentifier=keyid:always\nkeyUsage=critical,digitalSignature,keyEncipherment\n"
                                      "extendedKeyUsage=serverAuth\nsubjectAltName=" + san + "\n")
        run("openssl", "x509", "-req", "-in", name + ".csr", "-CA", "ca.crt", "-CAkey", "ca.key",
            "-CAcreateserial", "-days", days, "-out", name + ".crt", "-extfile", "extensions")
        run("openssl", "verify", "-x509_strict", "-purpose", "sslserver", "-CAfile", "ca.crt", name + ".crt")
    Path("runtime").mkdir()
    password = secret()
    Path("runtime/server.ssl.key-store-password").write_text(password)
    run("openssl", "pkcs12", "-export", "-inkey", "web.key", "-in", "web.crt", "-out",
        "web.p12", "-passout", "stdin", data=password + "\n")


def runtime_environment(db):
    jwt = base64.b64encode(secrets.token_bytes(32)).decode()
    CANARIES.append(jwt)
    Path("runtime/spring.datasource.password").write_text(db.runtime)
    Path("runtime/jwt.secret").write_text(jwt)
    Path("runtime/va.api.key").write_text(secret())
    return dict(SPRING_DATASOURCE_URL=db.url, SPRING_DATASOURCE_USERNAME="nextsitrep_runtime",
                SPRING_CONFIG_IMPORT=f"configtree:{Path('runtime').resolve()}/",
                SPRING_PROFILES_ACTIVE="aws-dev", TRUSTED_PROXY_IPS="127.0.0.1",
                CORS_ALLOWED_ORIGINS="https://app.example.test", SERVER_ADDRESS="127.0.0.1",
                SERVER_PORT="0", SERVER_SSL_ENABLED="true", SERVER_SSL_KEY_STORE_TYPE="PKCS12",
                SERVER_SSL_KEY_STORE=Path("web.p12").resolve().as_uri())


@contextmanager
def application(db):
    env = runtime_environment(db)
    with tempfile.TemporaryFile() as log:
        app = subprocess.Popen([JAVA, "-jar", JAR], env=env, stdin=subprocess.DEVNULL,
                               stdout=log, stderr=subprocess.STDOUT)
        try:
            for _ in range(120):
                text = os.pread(log.fileno(), 2_000_000, 0).decode(errors="replace")
                match = re.search("Tomcat started on port ([0-9]+)", text)
                if match and "Started VeteransConnectApplication" in text:
                    break
                check(app.poll() is None, "application startup failed " +
                      str(re.findall(r"[a-zA-Z]+Exception|[A-Z_]+ is required", text)[-8:]))
                time.sleep(.5)
            else:
                raise RuntimeError("startup timeout")
            origin = "https://127.0.0.1:" + match[1]
            check(db.sql("SELECT bool_and(ssl) FROM pg_stat_ssl JOIN pg_stat_activity USING(pid) "
                         "WHERE usename='nextsitrep_runtime'") == "t", "JDBC TLS missing")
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
    client = build_opener(ProxyHandler({}), HTTPCookieProcessor(cookies),
                          HTTPSHandler(context=ssl.create_default_context(cafile="ca.crt")))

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
    request.cookies = cookies
    return request


def reject_start(env, expected):
    result = subprocess.run([JAVA, "-jar", JAR], stdin=subprocess.DEVNULL, capture_output=True,
                            env=env, text=True, timeout=45)
    output = result.stdout + result.stderr
    redacted(output)
    check(result.returncode != 0 and expected in output, "missing failure: " + expected)
    print("Rejected startup:", expected)


def drill():
    check(JAR.is_file() and 'version "21.' in subprocess.run(
        [JAVA, "-version"], capture_output=True, text=True).stderr, "require the reviewed JAR and Java 21")
    guard = (DB / "require-pgdata.sh").read_text()
    run("docker", "run", "--rm", "-i", "--tmpfs", PGDATA, "--entrypoint", "sh", IMAGE,
        "-s", data=guard, rejection="Refusing PostgreSQL startup")
    run("openssl", "req", "-x509", "-newkey", "rsa:3072", "-nodes", "-days", "1",
        "-keyout", "private.pem", "-out", "recipient.pem", "-subj", "/CN=T19")
    certificates()
    users = [dict(email=f"fixture{i}@example.test", password=secret()) for i in range(2)]
    saved = []
    with cluster("source_t19") as source:
        source.probe("SELECT 1", "rejects connection", PGSSLMODE="disable")
        source.migrate(source.url.replace("localhost", "127.0.0.1"), "could not be verified")
        source.migrate(source.url.replace("/ca.crt", "/recipient.pem"), "PKIX")
        source.migrate(source.url.replace("/ca.crt", "/absent.crt"), "root certificate")
        source.migrate(source.url.split("?")[0], "Expected a verify-full")
        source.migrate()
        source.probe("SET ROLE nextsitrep_migrator", "permission denied")
        source.probe("CREATE TABLE public.denied(id int)", "permission denied")
        source.probe("UPDATE flyway_schema_history SET checksum=0 WHERE false", "permission denied")
        env = runtime_environment(source)
        Path("runtime/spring.datasource.password").unlink()
        reject_start(env, "SPRING_DATASOURCE_PASSWORD is required")
        Path("runtime/spring.datasource.password").write_text(source.runtime)
        reject_start(dict(env, SPRING_DATASOURCE_USERNAME="nextsitrep_migrator"), "must be nextsitrep_runtime")
        reject_start(dict(env, POSTGRES_PASSWORD=secret()), "POSTGRES_PASSWORD must not be supplied")
        source.runtime = secret()
        source.password("runtime", source.runtime)
        reject_start(env, "password authentication failed")
        source.sql((DB / "backup-role.sql").read_text())
        password = secret()
        source.password("backup", password)
        # No test mailbox in the deployable JAR. Seed legacy fixtures only in this disposable source.
        for i, user in enumerate(users):
            encoded = run("htpasswd", "-niBC", "10", "fixture", data=user["password"] + "\n").split(":", 1)[1]
            check(re.fullmatch(r"\$2[aby]\$10\$[./A-Za-z0-9]{53}", encoded), "invalid synthetic bcrypt")
            CANARIES.append(encoded)
            source.sql(f"""
                INSERT INTO users(id,email,first_name,last_name,branch_of_service,zip_code,password_hash,created_at,updated_at)
                VALUES(gen_random_uuid(),'fixture{i}@example.test','Synthetic','Tester','ARMY','12345','{encoded}',now(),now())
            """)
        with application(source) as origin:
            for i, user in enumerate(users):
                client = session(origin)
                try:
                    client("/api/v1/auth/registration-email", dict(email=user["email"]))
                except HTTPError as error:
                    check(error.code == 503, "missing transport must fail closed")
                else:
                    raise RuntimeError("packaged app accepted fake delivery")
                client("/api/v1/auth/login", user)
                saved.append(client(SAVED, dict(externalId="fixture", sourceApi="VA_FACILITIES",
                                                name="Fixture", category="HEALTHCARE", notes=secret()), 201))
                for cookie in client.cookies:
                    CANARIES.append(cookie.value)
            previous = client.cookies
        snapshot = source.snapshot()
        check([len(rows.splitlines()) for rows in snapshot[:3]] == [2, 2, 4], "source counts")
        backup = ["backup", "--directory", ".", "--certificate", "recipient.pem"]
        tool(*backup, *source.options("backup", secret()), rejection="psql failed")
        options = source.options("backup", password)
        tool(*backup, *options[:-1], "recipient.pem", rejection="psql failed")
        tool(*backup, *options[:-1], "missing.crt", rejection="missing CA")
        options[5].write_text(f"wrong.example.test:{source.port}:{source.name}:nextsitrep_backup:{password}\n")
        tool(*backup, *options[:-3], "wrong.example.test", "--db-ca", "ca.crt", rejection="psql failed")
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
            SELECT pg_get_userbyid(datdba)='postgres' FROM pg_database WHERE datname=current_database();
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
            check(any(c.name == "vc_session" for c in previous), "missing source JWT")
            foreign = session(origin)
            for cookie in previous:
                foreign.cookies.set_cookie(cookie)
            try:
                foreign(SAVED)
            except HTTPError as error:
                check(error.code in (401, 403), "wrong foreign session response")
                print("Rejected source JWT under independent recovery signing key")
            else:
                raise RuntimeError("foreign session accepted")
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
