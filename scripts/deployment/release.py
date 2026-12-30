"""Owner-operated Development release. No fetch, build, database restore or traffic switch."""
import argparse
from contextlib import contextmanager
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[2]
DB = ROOT / "scripts/database"
sys.path.insert(0, str(DB))
import recovery

STATE = Path("/var/lib/nextsitrep/releases")
FILES = Path("/run/nextsitrep")
SERVICES = ("backend", "frontend")
SHA = r"[a-f0-9]{40}"


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def call(*args, data=b"", timeout=120):
    result = subprocess.run(args, input=data, capture_output=True, timeout=timeout,
                            env={"PATH": os.environ["PATH"], "HOME": os.environ["HOME"],
                                 "GIT_OPTIONAL_LOCKS": "0", "LC_ALL": "C"})
    require(result.returncode == 0, str(args[0]) + " failed (output withheld)")
    return result.stdout


def text(*args, **kw):
    return call(*args, **kw).decode().strip()


def inspect(cid, field):
    return text("docker", "inspect", "--format", "{{" + field + "}}", cid)


def private(path, uid=0):
    info = path.lstat()
    require(stat.S_ISREG(info.st_mode) and info.st_uid == uid and info.st_size
            and not info.st_mode & 0o077, "missing or unsafe protected file")


@contextmanager
def lock(directory):
    fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield
    finally:
        os.close(fd)


def record(path, state, phase):
    state["phase"] = phase
    tmp = path.with_suffix(".new")
    with tmp.open("w") as f:
        json.dump(state, f, sort_keys=True)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, path)
    fd = os.open(path.parent, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)
    print("Recorded", phase, flush=True)


def validate_storage(cid, volume, identity, sql):
    mounts = json.loads(inspect(cid, "json .Mounts"))
    require(any(m.get("Name") == volume and m["Type"] == "volume" and
                m["Destination"] == "/var/lib/postgresql/data" for m in mounts), "wrong database volume")
    require(sql("SELECT system_identifier FROM pg_control_system()") == identity, "wrong cluster")
    require(sql("SHOW server_version_num").startswith("15"), "wrong server version")


def certificates(files, db_uid):
    key = files / "pg/server.key"
    leaf = files / "pg/server.crt"
    ca = files / "db-ca.crt"
    private(key, db_uid)
    for cert in (leaf, ca, files / "recipient.pem"):
        require(cert.is_file() and not cert.is_symlink() and not cert.stat().st_mode & 0o022,
                "unsafe certificate")
        call("openssl", "x509", "-in", cert, "-checkend", "604800", "-noout")
    call("openssl", "verify", "-purpose", "sslserver", "-verify_hostname", "postgres",
         "-CAfile", ca, "-untrusted", leaf, leaf)
    require(call("openssl", "pkey", "-in", key, "-pubout") ==
            call("openssl", "x509", "-in", leaf, "-pubkey", "-noout"), "server key mismatch")


def verify_mounts(service, mounts):
    expected = {str(FILES / "db-ca.crt"), *(str(FILES / "runtime" / name) for name in
                ("jwt.secret", "spring.datasource.password", "va.api.key"))} if service == "backend" else set()
    require({m["Destination"] for m in mounts} == expected and
            all(m["Source"] == m["Destination"] and not m["RW"] for m in mounts),
            "unexpected application mounts")


def transition_sql():
    # Use existing T15/T19 SQL without nesting their transaction boundaries.
    def body(name):
        sql = (DB / name).read_text()
        require(sql.count("BEGIN;") == sql.count("COMMIT;") == 1, "unexpected provisioning SQL")
        return sql.split("BEGIN;")[1].split("COMMIT;")[0]
    return ((DB / "transition.sql").read_text()
            .replace("-- PROVISION", body("roles.sql") + body("provision.sql"))
            .replace("-- BACKUP", body("backup-role.sql")))


class Release:
    def __init__(self, plan, model, files, directory):
        self.plan, self.model, self.files, self.directory = plan, model, files, directory
        self.db = plan["database"]
        self.sha = plan["commit"]
        self.project = model["name"]
        self.path = directory / (self.sha + ".json")
        self.archive = directory / self.sha

    def container(self, service, stopped=False):
        ids = text("docker", "ps", "-aq" if stopped else "-q", "--no-trunc", "--filter",
                   "label=com.docker.compose.project=" + self.project, "--filter",
                   "label=com.docker.compose.service=" + service).splitlines()
        require(len(ids) <= 1, "ambiguous service")
        return ids[0] if ids else ""

    def sql(self, query, *flags):
        return text("docker", "exec", "-i", "-u", "postgres", self.pg, "psql", "-XAtq",
                    "-v", "ON_ERROR_STOP=1", "-d", self.db, *flags, data=query.encode())

    def history(self):
        rows = self.sql("SELECT version,checksum,success FROM public.flyway_schema_history ORDER BY installed_rank")
        require(rows and all(row.endswith("|t") for row in rows.splitlines()), "invalid migration history")
        return hashlib.sha256(rows.encode()).hexdigest()

    def closed(self):
        require(not self.container("cloudflared"), "close traffic before deployment")

    def drained(self):
        self.closed()
        require(not any(self.container(s) for s in SERVICES), "stop writers and frontend first")
        require(self.sql("SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() "
                         "AND pid<>pg_backend_pid() AND backend_type='client backend'") == "0",
                "drain database clients")

    def preflight(self, legacy=False):
        require(re.fullmatch(SHA, self.sha) and re.fullmatch(r"[a-z][a-z0-9_]{0,62}", self.db),
                "invalid target")
        self.closed()
        self.pg = self.container("postgres")
        require(self.pg, "missing running database")
        validate_storage(self.pg, self.plan["volume"], self.plan["cluster"], self.sql)
        self.history()
        require(self.sql("SELECT string_agg(relname::text,',' ORDER BY relname) FROM pg_class "
                         "WHERE relnamespace='public'::regnamespace AND relkind IN ('r','p','S','v','m','f')")
                == "flyway_schema_history,saved_resources,users", "unreviewed database inventory")
        require(self.sql("SHOW ssl") == ("off" if legacy else "on"), "unexpected database transport")
        for service in SERVICES:
            ref = self.plan[service]
            require(re.fullmatch("sha256:[a-f0-9]{64}", ref), "immutable image ID required")
            revision = text("docker", "image", "inspect", "-f",
                            '{{index .Config.Labels "org.opencontainers.image.revision"}}', ref)
            require(revision == self.sha, "candidate revision mismatch")
        require(shutil.disk_usage(self.directory).free >= max(2**30, self.plan["min_free_bytes"]),
                "insufficient storage")
        certificates(self.files, self.plan["postgres_uid"])
        for name in ("migration.password", "backup.pass", "smoke.json"):
            private(self.files / name, self.plan["operator_uid"])
        for name in ("jwt.secret", "spring.datasource.password", "va.api.key"):
            private(self.files / "runtime" / name, self.plan["runtime_uid"])
        require(self.plan["recovery_ready"] is True and self.plan["traffic_closed"] is True,
                "owner readiness attestation required")

    def previous_images(self):
        previous = {}
        for service in SERVICES:
            cid = self.container(service, stopped=True)
            require(cid, "previous release missing")
            previous[service] = inspect(cid, ".Image")
        return previous

    def preserve(self):
        previous = self.previous_images()
        self.archive.mkdir(mode=0o700)
        # A sealed configuration bundle is provided by the previous release owner.
        shutil.copyfile("/etc/nextsitrep/previous.cms", self.archive / "previous.cms")
        require(digest(self.archive / "previous.cms") == self.plan["previous_config"],
                "previous configuration copy mismatch")
        call("docker", "image", "save", "-o", self.archive / "previous.tar",
             *previous.values(), timeout=600)
        return previous

    def backup(self, legacy):
        if legacy:
            # No TCP or password. Only this one-time, offline administrative socket export.
            dump = call("docker", "exec", "-u", "postgres", self.pg, "pg_dump", "-w",
                        "-h", "/var/run/postgresql", "-Fc", "--no-acl", "--no-owner", "-d",
                        self.db, *["--table=public." + t for t in recovery.TABLES], timeout=600)
            return recovery.seal(dump, self.archive, self.files / "recipient.pem")
        pid = inspect(self.pg, ".State.Pid")
        require(pid.isdecimal() and int(pid) > 1, "database namespace unavailable")
        # Enter only the network namespace. Host filesystem, passfile and process isolation remain.
        return text("nsenter", "--target", pid, "--net", "--", sys.executable, "-IB",
                    DB / "recovery.py", "backup", "--directory", self.archive,
                    "--certificate", self.files / "recipient.pem", "--database", self.db,
                    "--port", "5432", "--db-host", "postgres", "--db-ca", self.files / "db-ca.crt",
                    "--passfile", self.files / "backup.pass", timeout=600).split()

    def migrate(self):
        url = self.model["services"]["backend"]["environment"]["SPRING_DATASOURCE_URL"]
        network = self.model["networks"]["database"]["name"]
        call("docker", "run", "--rm", "--pull=never", "-i", "--network", network,
             "--read-only", "--tmpfs", "/tmp", "--cap-drop=ALL", "--security-opt=no-new-privileges",
             "--mount", f"type=bind,src={self.files}/db-ca.crt,dst=/run/nextsitrep/db-ca.crt,readonly",
             "-e", "SPRING_DATASOURCE_URL=" + url, "--entrypoint", "java", self.plan["backend"],
             "-Dloader.main=com.veteransconnect.config.DatabaseMigration", "-cp", "/app/app.jar",
             "org.springframework.boot.loader.launch.PropertiesLauncher",
             data=(self.files / "migration.password").read_bytes(), timeout=300)

    def start(self, service):
        self.closed()
        spec = self.model["services"][service]
        spec.pop("build", None)
        spec["image"] = self.plan[service]
        call("docker", "compose", "--env-file", "/dev/null", "-p", self.project, "-f", "-",
             "up", "-d", "--no-build", "--pull", "never", "--no-deps", service,
             data=json.dumps(self.model).replace("$", "$$").encode(), timeout=180)
        self.health(service)

    def health(self, service):
        cid = self.container(service)
        require(cid and inspect(cid, ".Image") == self.plan[service], "wrong running image")
        if self.project == "nextsitrep-development":
            verify_mounts(service, json.loads(inspect(cid, "json .Mounts")))
        deadline = time.monotonic() + 120
        while time.monotonic() < deadline:
            if service == "backend":
                status = inspect(cid, ".State.Health.Status")
                require(status != "unhealthy", "backend unhealthy")
                if status == "healthy":
                    return
            else:
                try:
                    call("docker", "exec", cid, "node", "-e",
                         'fetch("http://127.0.0.1:3000/",{redirect:"manual",signal:AbortSignal.timeout(4000)})'
                         '.then(r=>process.exit(r.status===200?0:1)).catch(()=>process.exit(1))', timeout=8)
                    return
                except RuntimeError:
                    pass
            time.sleep(2)
        raise RuntimeError("readiness timeout")

    def smoke(self):
        self.closed()
        call("docker", "exec", "-i", self.container("frontend"), "node", "-e",
             (ROOT / "scripts/deployment/smoke.js").read_text(),
             data=(self.files / "smoke.json").read_bytes(), timeout=30)


def digest(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def execute(job, action, confirmation="", rollback=""):
    """Caller holds the host lock. Only verified phases can advance."""
    state = json.loads(job.path.read_text()) if job.path.exists() else {}
    phase = state.get("phase")
    require(not state or state["plan"] == job.plan, "release plan changed")
    legacy = action in ("prepare-legacy", "transition", "dry-run-legacy")
    job.preflight(legacy)
    if action == "dry-run" or action == "dry-run-legacy":
        return
    if action in ("prepare", "prepare-legacy"):
        require(not phase and not job.archive.exists(), "release exists; inspect journal")
        job.drained()
        state = dict(plan=job.plan, before=job.history(), legacy=legacy)
        record(job.path, state, "preserving")
        state["previous"] = job.preserve()
        record(job.path, state, "backing-up")
        name, checksum = job.backup(legacy)
        require(digest(job.archive / name) == checksum, "backup read-back mismatch")
        state.update(artifact=name, checksum=checksum)
        record(job.path, state, "awaiting-recovery-verification")
        print("Verify independently:", name, checksum)
        return
    require(phase and confirmation == state.get("checksum") and confirmation and
            digest(job.archive / state["artifact"]) == confirmation, "verified recovery point required")
    if action == "transition":
        require(phase == "awaiting-recovery-verification" and state["legacy"], "unsafe transition")
        job.drained()
        require(job.history() == state["before"], "history changed")
        record(job.path, state, "transitioning")
        job.sql(transition_sql(), "-v", "database=" + job.db, "-v", "cluster=" + job.plan["cluster"],
                "-v", "approval=transition-" + job.plan["cluster"] + "-" + job.db,
                "-v", "digest=" + confirmation)
        record(job.path, state, "awaiting-tls-cutover")
        return
    if action == "rollback":
        job.drained()
        require(phase in ("migrated", "starting-backend", "backend-ready", "starting-frontend",
                          "verified-traffic-closed", "recheck-failed"), "rollback requires reviewed state")
        require(re.fullmatch(SHA, rollback) and rollback != job.sha, "invalid rollback")
        prior = json.loads((job.directory / (rollback + ".json")).read_text())
        require(prior["plan"]["commit"] == rollback and prior["phase"] == "verified-traffic-closed" and prior["schema"] == job.history()
                and all(prior["plan"][s] == state["previous"][s] for s in SERVICES)
                and all(prior["plan"][k] == job.plan[k] for k in ("database", "cluster", "volume", "config", "compose_sha256", "host_id")),
                "incompatible release: separate recovery decision required")
        job.plan = prior["plan"]
        job.sha = rollback
        job.preflight()
        record(job.path, state, "rolling-back")
        for service in SERVICES:
            job.start(service)
        job.smoke()
        record(job.path, state, "rolled-back-traffic-closed")
        return
    require(action == "apply", "unsupported action")
    if phase in ("verified-traffic-closed", "recheck-failed"):
        try:
            require(job.history() == state["schema"], "schema drift")
            for service in SERVICES:
                job.health(service)
            job.smoke()
        except (RuntimeError, OSError, subprocess.TimeoutExpired):
            record(job.path, state, "recheck-failed")
            raise
        if phase == "recheck-failed":
            record(job.path, state, "verified-traffic-closed")
        return
    if phase in ("awaiting-tls-cutover", "awaiting-recovery-verification"):
        require(state["legacy"] == (phase == "awaiting-tls-cutover"), "transition required")
        job.drained()
        require(job.history() == state["before"], "history drift")
        record(job.path, state, "migrating")
        job.migrate()
        state["schema"] = job.history()
        record(job.path, state, "migrated")
    else:
        require(phase in ("migrated", "backend-ready") and job.history() == state["schema"],
                "interrupted mutation: operator review required")
    if state["phase"] == "migrated":
        record(job.path, state, "starting-backend")
        job.start("backend")
        record(job.path, state, "backend-ready")
    else:
        job.health("backend")
    record(job.path, state, "starting-frontend")
    job.start("frontend")
    job.smoke()
    record(job.path, state, "verified-traffic-closed")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--environment", required=True, choices=["aws-dev"])
    parser.add_argument("--commit", required=True)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--dry-run", action="store_true", help="non-mutating preflight (default)")
    mode.add_argument("--action", choices=["dry-run", "dry-run-legacy", "prepare", "prepare-legacy",
                                            "transition", "apply", "rollback"], default="dry-run")
    parser.add_argument("--verified-backup", default="")
    parser.add_argument("--rollback-to", default="")
    args = parser.parse_args()
    require(not args.rollback_to or args.action == "rollback", "rollback target requires rollback action")
    require(os.geteuid() == 0 and ROOT == Path("/opt/nextsitrep/app") and Path.cwd() == ROOT,
            "dedicated Development host required")
    for tool in ("git", "docker", "openssl", "nsenter", "psql", "pg_dump", "pg_restore"):
        require(shutil.which(tool), "missing " + tool)
    require(sys.version_info >= (3, 11), "Python 3.11 required")
    recovery.private(STATE, directory=True)
    with lock(STATE):
        require(re.fullmatch(SHA, args.commit) and text("git", "branch", "--show-current") == "main"
                and text("git", "rev-parse", "HEAD") == text("git", "rev-parse", "origin/main") == args.commit
                and not text("git", "status", "--porcelain", "-uall"), "stage clean approved main first")
        directory = Path("/etc/nextsitrep")
        manifest = directory / "release.json"
        private(manifest)
        plan = json.loads(manifest.read_text())
        expected = {"commit", "environment", "database", "volume", "cluster", "backend", "frontend",
                    "min_free_bytes", "config", "previous_config", "postgres_uid", "runtime_uid",
                    "operator_uid", "traffic_closed", "recovery_ready", "host_id", "compose_sha256"}
        require(set(plan) == expected and plan["host_id"] == digest(Path("/etc/machine-id"))
                and plan["compose_sha256"] == digest(ROOT / "docker-compose.aws-dev.yml"),
                "unexpected release manifest, host or Compose definition")
        require(re.fullmatch(r"[0-9]{10,20}", plan["cluster"])
                and re.fullmatch(r"[A-Za-z0-9_.-]+", plan["volume"]), "invalid storage identity")
        require(plan["commit"] == args.commit and plan["environment"] == args.environment
                and plan["operator_uid"] == 0 and plan["runtime_uid"] == 10001, "approval mismatch")
        require(text("docker", "context", "inspect", "--format",
                     '{{.Endpoints.docker.Host}}') == "unix:///var/run/docker.sock", "local Docker required")
        for client in ("pg_dump", "pg_restore", "psql"):
            require(re.search(r"PostgreSQL\) (1[6-9]|[2-9][0-9])\.", text(client, "--version")),
                    "PostgreSQL 16+ clients required")
        settings = directory / "compose.env"
        private(settings)
        require(digest(settings) == plan["config"], "configuration drift")
        model = json.loads(call("docker", "compose", "--env-file", settings, "-f",
                                "docker-compose.aws-dev.yml", "config", "--format", "json"))
        require(model["volumes"]["postgres_data"]["name"] == plan["volume"]
                and model["services"]["postgres"]["environment"]["POSTGRES_DB"] == plan["database"],
                "database mismatch")
        model["services"].pop("cloudflared")
        job = Release(plan, model, FILES, STATE)
        require(job.project == "nextsitrep-development", "unexpected Compose project")
        if args.action not in ("dry-run-legacy", "prepare-legacy", "transition"):
            pg = job.container("postgres")
            require(pg and not json.loads(inspect(pg, "json .HostConfig.PortBindings")),
                    "missing or published database")
            require(call("docker", "exec", pg, "cat", "/opt/nextsitrep/pg_hba.conf")
                    == (DB / "pg_hba.conf").read_bytes(), "unexpected authentication rules")
        if args.action in ("transition", "apply", "rollback"):
            require(digest(job.archive / "previous.cms") == plan["previous_config"]
                    and (job.archive / "previous.tar").stat().st_size, "previous artifacts missing")

        if args.action in ("prepare", "prepare-legacy", "dry-run", "dry-run-legacy"):
            bundle = directory / "previous.cms"
            private(bundle)
            require(digest(bundle) == plan["previous_config"], "prior configuration mismatch")
            previous = job.previous_images()
            size = sum(int(text("docker", "image", "inspect", "-f", "{{.Size}}", image))
                       for image in previous.values())
            require(shutil.disk_usage(STATE).free > size + plan["min_free_bytes"], "storage reserve")
        if args.action in ("apply", "rollback", "transition"):
            receipt = directory / "recovery-verified.json"
            private(receipt)
            require(json.loads(receipt.read_text()) == dict(commit=args.commit,
                    cluster=plan["cluster"], database=plan["database"], sha256=args.verified_backup,
                    restored=True, off_host=True), "independent recovery approval missing")
        execute(job, args.action, args.verified_backup, args.rollback_to)
        print("Gate complete. No traffic admission performed.")


if __name__ == "__main__":
    os.umask(0o077)
    try:
        main()
    except (OSError, RuntimeError, ValueError, KeyError, subprocess.TimeoutExpired, recovery.Refused) as error:
        sys.exit(str(error) if isinstance(error, (RuntimeError, recovery.Refused)) else "Release refused; review state")
