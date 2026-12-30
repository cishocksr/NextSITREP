#!/bin/sh
# Existing deployments only. Bootstrap must be a separate, approved operation.
set -eu
if [ "${PGDATA:-}" != /var/lib/postgresql/data ] ||
   ! awk -v dir="$PGDATA" '$5 == dir {found=1} END {exit !found}' /proc/self/mountinfo ||
   [ ! -s "$PGDATA/global/pg_control" ] || [ ! -d "$PGDATA/base" ] ||
   [ "$(cat "$PGDATA/PG_VERSION" 2>/dev/null)" != 15 ]; then
    echo 'Refusing PostgreSQL startup: expected mounted, initialized PostgreSQL 15 storage.' >&2
    exit 1
fi
exec docker-entrypoint.sh postgres \
    -c ssl=on -c ssl_min_protocol_version=TLSv1.2 \
    -c ssl_cert_file=/run/nextsitrep/pg/server.crt \
    -c ssl_key_file=/run/nextsitrep/pg/server.key \
    -c hba_file=/opt/nextsitrep/pg_hba.conf -c password_encryption=scram-sha-256
