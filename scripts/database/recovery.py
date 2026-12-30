"""T19 logical recovery for a dedicated PostgreSQL 15 database on loopback."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tempfile
from datetime import datetime, timezone

TABLES = ("users", "saved_resources", "flyway_schema_history")


class Refused(Exception):
    pass


def require(condition, message):
    if not condition:
        raise Refused(message)


def private(path, directory=False):
    info = path.lstat()
    kind = stat.S_ISDIR if directory else stat.S_ISREG
    require(kind(info.st_mode) and info.st_uid == os.getuid() and not info.st_mode & 0o077,
            "expected an owner-only file or directory")


def run(args, data=None, connection=None):
    # Do not inherit PGHOST, service files, passwords, startup SQL or client options.
    env = {"PATH": os.environ["PATH"], "LC_ALL": "C", "PGCONNECT_TIMEOUT": "5",
           "PGREQUIREAUTH": "scram-sha-256"}
    if connection:
        env.update(PGPASSFILE=str(connection.passfile.absolute()), PGHOSTADDR="127.0.0.1",
                   PGSSLMODE="verify-full", PGSSLROOTCERT=str(connection.db_ca.absolute()),
                   PGSSLMINPROTOCOLVERSION="TLSv1.2", PGGSSENCMODE="disable")
    result = subprocess.run(args, input=data or b"", capture_output=True, env=env)
    require(result.returncode == 0, args[0] + " failed (diagnostics withheld)")
    return result.stdout


def connect(args, role, check):
    private(args.passfile)
    require(re.fullmatch("[a-z][a-z0-9_]{0,62}", args.database) and 1 <= args.port <= 65535,
            "invalid database or port")
    require(args.db_ca.is_file() and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9.-]*", args.db_host),
            "missing CA or invalid database identity")
    options = ["-w", "-h", args.db_host, "-p", str(args.port), "-U", role, "-d", args.database]
    sql = f"""
        SELECT current_database()='{args.database}' AND session_user=current_user
          AND current_user='{role}' AND current_setting('server_version_num')::int / 10000=15
          AND NOT (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls OR rolinherit)
          AND NOT EXISTS (SELECT FROM pg_auth_members WHERE member=r.oid)
          AND NOT has_database_privilege(current_database(),'CREATE,TEMP')
          AND ({check}) FROM pg_roles r WHERE rolname=current_user
    """
    value = run(["psql", "-XAtq", *options, "-v", "ON_ERROR_STOP=1", "-c", sql], connection=args)
    require(value.strip() == b"t", "database identity, privileges or inventory rejected")
    return options


def backup(args):
    private(args.directory, directory=True)
    options = connect(args, "nextsitrep_backup", """
        NOT has_schema_privilege('public','CREATE')
        AND (SELECT array_agg(relname::text ORDER BY relname) FROM pg_class
             WHERE relnamespace='public'::regnamespace AND relkind IN ('r','p','S','v','m','f'))
            = ARRAY['flyway_schema_history','saved_resources','users']
        AND NOT EXISTS (SELECT FROM pg_class WHERE relnamespace='public'::regnamespace
             AND relkind='r' AND (has_table_privilege(oid,'DELETE,TRUNCATE,TRIGGER')
             OR has_any_column_privilege(oid,'INSERT,UPDATE,REFERENCES')))
    """)
    tables = ["--table=public." + t for t in TABLES]
    dump = run(["pg_dump", *options, "-Fc", "--no-acl", "--strict-names", *tables],
               connection=args)
    print(*seal(dump, args.directory, args.certificate))


def seal(dump, directory, certificate):
    """Shared encrypted publication for T19 and the offline legacy socket export."""
    private(directory, directory=True)
    inspect_archive(dump)
    encrypted = run(["openssl", "cms", "-encrypt", "-binary", "-aes-256-gcm", "-outform", "DER",
                     "-recip", str(certificate), "-keyopt", "rsa_padding_mode:oaep"], dump)
    digest = hashlib.sha256(encrypted).hexdigest()
    name = datetime.now(timezone.utc).strftime("nextsitrep-%Y%m%dT%H%M%S%fZ.cms")
    # Link only a fully written file. Existing recovery points cannot be overwritten.
    with tempfile.NamedTemporaryFile(dir=directory) as tmp:
        tmp.write(encrypted)
        tmp.flush()
        os.fsync(tmp.fileno())
        target = directory / name
        os.link(tmp.name, target)
    require(hashlib.sha256(target.read_bytes()).hexdigest() == digest, "backup read-back failed")
    return name, digest


def inspect_archive(dump):
    toc = run(["pg_restore", "--list"], dump)
    for table in TABLES:
        require(b" TABLE DATA public " + table.encode() + b" " in toc, "missing table data")
    run(["pg_restore", "--file=/dev/null", "--no-owner", "--no-acl"], dump)


def recover(args):
    private(args.archive)
    private(args.key)
    encrypted = args.archive.read_bytes()
    require(hashlib.sha256(encrypted).hexdigest() == args.sha256, "archive digest mismatch")
    dump = run(["openssl", "cms", "-decrypt", "-binary", "-inform", "DER", "-inkey",
                str(args.key), "-recip", str(args.certificate)], encrypted)
    inspect_archive(dump)
    if args.action == "restore":
        require(re.fullmatch("recovery_[a-z0-9_]{1,50}", args.database)
                and args.confirm == args.database, "unsafe restore target")
        options = connect(args, "nextsitrep_migrator", """
            has_schema_privilege('public','CREATE')
            AND (SELECT shobj_description(oid,'pg_database') FROM pg_database
                 WHERE datname=current_database())='T19 isolated restore: ' || current_database()
            AND NOT EXISTS (SELECT FROM pg_namespace WHERE nspname !~ '^pg_'
                            AND nspname NOT IN ('information_schema','public'))
            AND NOT EXISTS (SELECT FROM pg_class WHERE relnamespace='public'::regnamespace)
            AND NOT EXISTS (SELECT FROM pg_proc WHERE pronamespace='public'::regnamespace)
            AND NOT EXISTS (SELECT FROM pg_type WHERE typnamespace='public'::regnamespace)
            AND NOT EXISTS (SELECT FROM pg_stat_activity WHERE datname=current_database()
                            AND pid<>pg_backend_pid())
        """)
        run(["pg_restore", *options, "--single-transaction", "--exit-on-error",
             "--no-owner", "--no-acl"], dump, args)
    print(args.action + " succeeded")


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    for action in ("backup", "verify", "restore"):
        cmd = commands.add_parser(action)
        cmd.add_argument("--certificate", type=Path, required=True)
        if action != "verify":
            cmd.add_argument("--database", required=True)
            cmd.add_argument("--port", type=int, required=True)
            cmd.add_argument("--db-host", required=True, help="certificate identity, TCP remains loopback")
            cmd.add_argument("--db-ca", type=Path, required=True)
            cmd.add_argument("--passfile", type=Path, required=True)
        if action == "backup":
            cmd.add_argument("--directory", type=Path, required=True)
        else:
            cmd.add_argument("--archive", type=Path, required=True)
            cmd.add_argument("--sha256", required=True)
            cmd.add_argument("--key", type=Path, required=True)
        if action == "restore":
            cmd.add_argument("--confirm", required=True)
    args = parser.parse_args()
    try:
        if args.action == "backup":
            backup(args)
        else:
            recover(args)
    except Refused as error:
        sys.exit(str(error))
    except OSError:
        sys.exit("local file or executable unavailable")


if __name__ == "__main__":
    main()
