"""T22. Disposable Compose project only. Inputs: reviewed backend/frontend image IDs and canary file."""
import argparse
from contextlib import contextmanager
import io
import json
import os
from pathlib import Path
import re
import runpy
import secrets
import subprocess
import sys
import tarfile
import tempfile
import time
import zipfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts/deployment"))
import release as r

fixture = runpy.run_path(str(ROOT / "scripts/ci/test-recovery.py"))
secret = fixture["secret"]
PG = fixture["IMAGE"]
JAVA = fixture["JAVA"]
work = Path.cwd()


def scan(data):
    r.require(not any(x.encode() in data for x in fixture["CANARIES"]), "synthetic secret exposed")


def image_check(image, service):
    scan(r.call("docker", "image", "inspect", image))
    scan(r.call("docker", "history", "--no-trunc", image))
    r.call("docker", "image", "save", "-o", "layers.tar", image, timeout=300)
    with tarfile.open("layers.tar") as outer:
        manifest = json.load(outer.extractfile("manifest.json"))[0]
        scan(outer.extractfile(manifest["Config"]).read())
        for name in manifest["Layers"]:
            with tarfile.open(fileobj=outer.extractfile(name), mode="r|*") as layer:
                for entry in layer:
                    scan(entry.name.encode())
                    if entry.isfile():
                        stream = layer.extractfile(entry)
                        if entry.name.lstrip("./") == "app/app.jar":
                            with zipfile.ZipFile(io.BytesIO(stream.read())) as jar:
                                for f in jar.namelist():
                                    scan(jar.read(f))
                                    if f.startswith("BOOT-INF/"):
                                        jar.extract(f)
                        else:
                            tail = b""
                            while block := stream.read(1024 * 1024):
                                scan(tail + block)
                                tail = block[-256:]
    Path("layers.tar").unlink()
    print(service, "history, metadata and layers clean:", len(manifest["Layers"]))


def compose(model, *args):
    return r.call("docker", "compose", "--env-file", "/dev/null", "-p", model["name"], "-f", "-",
                  *args, data=json.dumps(model).replace("$", "$$").encode())


def isolated(project, plan):
    env = dict(PATH=os.environ["PATH"], HOME=os.environ["HOME"], LOCAL_DB_TLS_DIR=str(work / "pg"),
               POSTGRES_DB=plan["database"], POSTGRES_PASSWORD="unused", JWT_SECRET="unused",
               SPRING_DATASOURCE_PASSWORD="unused", VA_API_KEY="unused")
    result = subprocess.run(["docker", "compose", "--env-file", "/dev/null", "--profile", "full-stack",
                             "-p", project, "-f", ROOT / "docker-compose.yml", "-f",
                             ROOT / "docker-compose.local-tls.yml", "config", "--format", "json"],
                            env=env, check=True, capture_output=True)
    model = json.loads(result.stdout)
    services = model["services"]
    services.pop("pgadmin", None)
    network = model["networks"].pop("vet-connect-network")
    model["networks"] = {"database": network}
    for name, service in services.items():
        for key in ("container_name", "ports", "profiles", "build", "restart"):
            service.pop(key, None)
        service["networks"] = {"database": None}
        if name != "postgres":
            service["image"] = plan[name]
    model["volumes"] = {k: {"name": project + "-" + k, "external": True}
                        for k in ("data", "tls", "runtime")}
    db = services["postgres"]
    db.update(image=PG, environment={"POSTGRES_DB": plan["database"]},
              volumes=["data:/var/lib/postgresql/data"], ports=["127.0.0.1::5432"],
              entrypoint=["sh", "-ec", """
                chown postgres:postgres "$PGDATA"
                exec su -s /bin/sh postgres -c '
                    set -e
                    initdb --auth-local=peer --auth-host=scram-sha-256 --encoding=UTF8 --locale=C
                    echo "host all postgres all scram-sha-256" >> "$PGDATA/pg_hba.conf"
                    exec postgres -c listen_addresses="*"
                '
              """])
    db.pop("command")
    db.pop("healthcheck")
    backend = services["backend"]
    for key in ("SPRING_DATASOURCE_PASSWORD", "JWT_SECRET", "VA_API_KEY"):
        backend["environment"].pop(key)
    backend["environment"]["SPRING_CONFIG_IMPORT"] = "configtree:/run/nextsitrep/runtime/"
    backend["environment"]["SPRING_DATASOURCE_URL"] = backend["environment"]["SPRING_DATASOURCE_URL"].replace(
        "/run/db/ca.crt", "/run/nextsitrep/db-ca.crt")
    backend["volumes"] = ["runtime:/run/nextsitrep/runtime:ro",
                          str(work / "db-ca.crt") + ":/run/nextsitrep/db-ca.crt:ro"]
    backend["healthcheck"].update(interval="3s", start_period="15s", retries=12)
    return model


def volume_files(volume, files, uid):
    # Deliver only the approved files on stdin. No host credential tree bind.
    for name, data in files.items():
        r.call("docker", "run", "--rm", "-i", "--network", "none", "--tmpfs", fixture["PGDATA"],
               "--mount", "type=volume,src=" + volume + ",dst=/stage", "--entrypoint", "sh", PG,
               "-ec", 'umask 077; cat > "/stage/$1"; chown "$2" "/stage/$1"', "sh", name, str(uid),
               data=data)


def start_database(job):
    compose(job.model, "up", "-d", "--no-build", "--no-deps", "--pull", "never", "postgres")
    job.pg = job.container("postgres")
    for _ in range(60):
        if subprocess.run(["docker", "exec", "-u", "postgres", job.pg, "pg_isready", "-q"],
                          capture_output=True).returncode == 0:
            break
        time.sleep(1)
    else:
        raise RuntimeError("database failed to start")
    port = r.text("docker", "port", job.pg, "5432/tcp")
    r.require(re.fullmatch(r"127\.0\.0\.1:\d+", port), "unexpected port")
    return port.split(":")[1]


def seed(job, port, user):
    # Synthetic pre-T15 snapshot only. Use the candidate's Flyway library, not forged history.
    admin = secret()
    job.sql(admin + "\n" + admin + "\n", "-c", r"\password postgres")
    Path("Seed.java").write_text("""
        import org.flywaydb.core.Flyway;
        import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
        import java.io.*;
        import java.sql.*;
        class Seed {
          public static void main(String[] args) throws Exception {
            var in = new BufferedReader(new InputStreamReader(System.in));
            var url = "jdbc:postgresql://127.0.0.1:" + args[0] + "/drill";
            var pw = in.readLine();
            Flyway.configure().dataSource(url,"postgres",pw).target("1").load().migrate();
            try (var c=DriverManager.getConnection(url,"postgres",pw)) {
              var a=c.prepareStatement("INSERT INTO users VALUES(gen_random_uuid(),?,'Test','Fixture','MARINES','12345',?,now(),now())");
              a.setString(1,in.readLine());
              a.setString(2,new BCryptPasswordEncoder().encode(in.readLine()));
              a.executeUpdate();
              var b=c.prepareStatement("INSERT INTO saved_resources(id,user_id,external_id,source_api,resource_name,category,notes,saved_at,updated_at) SELECT gen_random_uuid(),id,'t22','synthetic','Fixture','HEALTHCARE',?,now(),now() FROM users");
              b.setString(1,in.readLine());
              b.executeUpdate();
            }
          }
        }
    """)
    scan(r.call(JAVA, "-cp", "BOOT-INF/classes:BOOT-INF/lib/*", "Seed.java", port,
                data=("\n".join([admin, user["email"], user["password"], user["notes"]]) + "\n").encode()))


@contextmanager
def storage(model):
    created = []
    project = model["name"]
    try:
        for spec in model["volumes"].values():
            name = spec["name"]
            r.require(name not in r.text("docker", "volume", "ls", "-q").splitlines(), "volume exists")
            r.call("docker", "volume", "create", "--label", "t22=" + project, name)
            created.append(name)
        yield
    finally:
        # Only remove containers and volumes created under the random drill identity.
        for cid in r.text("docker", "ps", "-aq", "--filter", "label=com.docker.compose.project=" + project).split():
            r.call("docker", "rm", "-f", cid)
        for net in r.text("docker", "network", "ls", "-q", "--filter",
                          "label=com.docker.compose.project=" + project).split():
            r.call("docker", "network", "rm", net)
        for name in created:
            if r.text("docker", "volume", "inspect", "-f", '{{index .Labels "t22"}}', name) == project:
                r.call("docker", "volume", "rm", name)
        print("Removed disposable project", project)


class Drill(r.Release):
    def preserve(self):
        # There is no previous secure application on the synthetic legacy host.
        self.archive.mkdir(mode=0o700)
        return {}


def drill(args):
    global work
    work = Path.cwd()
    project = "t22" + secrets.token_hex(6)
    fixture["CANARIES"].append(args.canary.read_text().strip())
    plan = dict(database="drill", volume=project + "-data", commit=args.commit, backend=args.backend,
                frontend=args.frontend, operator_uid=os.getuid(), runtime_uid=os.getuid(),
                postgres_uid=os.getuid(), min_free_bytes=2**30, recovery_ready=True, traffic_closed=True)
    for svc in r.SERVICES:
        r.require(re.fullmatch("sha256:[a-f0-9]{64}", plan[svc]), "immutable ID required")
        image_check(plan[svc], svc)
    fixture["certificates"]("14", "DNS:localhost,DNS:postgres")
    # The T18 test browser listener is not needed for local Compose.
    Path("runtime/server.ssl.key-store-password").unlink()
    Path("pg").mkdir()
    for f in ("server.key", "server.crt"):
        os.link(f, Path("pg") / f)
    Path("db-ca.crt").write_bytes(Path("ca.crt").read_bytes())
    Path("db-ca.crt").chmod(0o644)
    fixture["run"]("openssl", "req", "-x509", "-newkey", "rsa:3072", "-nodes", "-days", "30",
                   "-keyout", "private.pem", "-out", "recipient.pem", "-subj", "/CN=T22")
    user = dict(email="drill@example.test", password=secret(), externalId="t22", notes=secret())
    Path("smoke.json").write_text(json.dumps(user))
    passwords = {k: secret() for k in ("migrator", "runtime", "backup")}
    Path("migration.password").write_text(passwords["migrator"])
    Path("backup.pass").write_text("localhost:5432:drill:nextsitrep_backup:" + passwords["backup"])
    for k, value in {"spring.datasource.password": passwords["runtime"], "jwt.secret": fixture["base64"].b64encode(
            secrets.token_bytes(32)).decode(), "va.api.key": secret()}.items():
        fixture["CANARIES"].append(value)
        (Path("runtime") / k).write_text(value)
    model = isolated(project, plan)
    job = Drill(plan, model, work, work)
    with storage(model), r.lock(work):
        volume_files(project + "-tls", {p.name: p.read_bytes() for p in Path("pg").iterdir()}, 70)
        volume_files(project + "-runtime", {p.name: p.read_bytes() for p in Path("runtime").iterdir()}, 10001)
        port = start_database(job)
        r.call("docker", "exec", "-u", "postgres", job.pg, "createdb", job.db)
        seed(job, port, user)
        plan["cluster"] = job.sql("SELECT system_identifier FROM pg_control_system()")
        r.execute(job, "dry-run-legacy")
        r.execute(job, "prepare-legacy")
        state = json.loads(job.path.read_text())
        verify = ["--archive", job.archive / state["artifact"], "--sha256", state["checksum"],
                  "--certificate", "recipient.pem", "--key", "private.pem"]
        fixture["tool"]("verify", *verify)
        with fixture["cluster"]("recovery_t22") as target:
            target.sql("COMMENT ON DATABASE recovery_t22 IS 'T19 isolated restore: recovery_t22'")
            fixture["tool"]("restore", *verify, *target.options("migrator", target.migration), "--confirm", target.name)
            for table in r.recovery.TABLES:
                query = f"SELECT row_to_json(t) FROM {table} t"
                r.require(target.sql(query) == job.sql(query), "restored data mismatch")
        print("Legacy socket backup restored and compared")
        r.execute(job, "transition", state["checksum"])
        for role, pw in passwords.items():
            job.sql(pw + "\n" + pw + "\n", "-c", r"\password nextsitrep_" + role)
        job.sql("ALTER ROLE postgres PASSWORD NULL")
        db = model["services"]["postgres"]
        db.update(entrypoint=["sh", "/opt/nextsitrep/require-pgdata.sh"],
                  volumes=["data:/var/lib/postgresql/data", "tls:/run/nextsitrep/pg:ro"] +
                          [f"{r.DB}/{f}:/opt/nextsitrep/{f}:ro" for f in ("pg_hba.conf", "require-pgdata.sh")])
        port = start_database(job)
        r.execute(job, "apply", state["checksum"])
        ids = [job.container(s) for s in r.SERVICES]
        r.execute(job, "apply", state["checksum"])
        r.require(ids == [job.container(s) for s in r.SERVICES], "same-SHA service replacement")
        for cid in [job.pg, *ids]:
            scan(r.call("docker", "inspect", cid))
            logs = subprocess.run(["docker", "logs", cid], capture_output=True, check=True)
            scan(logs.stdout + logs.stderr)
        r.require(job.sql("SELECT branch_of_service FROM users") == "MARINE_CORPS", "V2 not applied")
        r.require(job.sql("SELECT count(*) FROM pg_tables WHERE schemaname='public' "
                          "AND tableowner='nextsitrep_migrator'") == "3", "owner mismatch")
        r.require(job.sql("SELECT bool_and(ssl) FROM pg_stat_ssl JOIN pg_stat_activity USING(pid) "
                          "WHERE usename='nextsitrep_runtime'") == "t", "runtime TLS absent")
        Path("backup.pass").write_text(f"postgres:{port}:drill:nextsitrep_backup:" + passwords["backup"])
        name, checksum = fixture["tool"]("backup", "--directory", ".", "--certificate", "recipient.pem",
                 "--database", "drill", "--port", port, "--db-host", "postgres", "--db-ca", "ca.crt",
                 "--passfile", "backup.pass").split()
        fixture["tool"]("verify", "--archive", name, "--sha256", checksum, "--certificate", "recipient.pem",
                        "--key", "private.pem")
        print("Verified T19 TLS backup, diagnostics, migration, repeated SHA and authenticated private notes")


if __name__ == "__main__":
    os.umask(0o077)
    parser = argparse.ArgumentParser()
    for k in ("backend", "frontend", "commit"):
        parser.add_argument("--" + k, required=True)
    parser.add_argument("--canary", required=True, type=Path)
    args = parser.parse_args()
    args.canary = args.canary.resolve()
    with tempfile.TemporaryDirectory(prefix="t22-") as tmp:
        os.chdir(tmp)
        try:
            drill(args)
        finally:
            os.chdir(ROOT)
