#!/usr/bin/env bash
# Disposable PostgreSQL 15 only. No Compose project, host data mounts or external DB URL.
set -euo pipefail
cd "$(dirname "$0")/../../backend"
image=postgres:15-alpine@sha256:3d0f7584ed7d04e27fa050d6683a74746608faf21f202be78460d679cc56461f
export POSTGRES_PASSWORD
POSTGRES_PASSWORD=$(openssl rand -hex 32)
container=$(docker run --detach --rm --tmpfs /var/lib/postgresql/data:rw,size=256m \
    --publish 127.0.0.1::5432 --env POSTGRES_PASSWORD --env POSTGRES_USER=t11 \
    --env POSTGRES_DB=t11 "$image")
trap 'docker stop --timeout 10 "$container" >/dev/null' EXIT
trap 'exit 1' INT TERM

for ((i=0; i<60; i++)); do
    if docker exec "$container" pg_isready -q -h 127.0.0.1 -U t11 -d t11; then
        break
    fi
    sleep 1
done
docker exec "$container" pg_isready -h 127.0.0.1 -U t11 -d t11
docker exec "$container" createdb -U t11 t11_upgrade
port=$(docker port "$container" 5432/tcp)
[[ $port =~ ^127\.0\.0\.1:([0-9]+)$ ]]
export T11_PORT="${BASH_REMATCH[1]}"
# Isolate Spring/Flyway settings and pass the disposable password over stdin.
printf '%s\n' "$POSTGRES_PASSWORD" | env -i HOME="$HOME" PATH="$PATH" \
    MAVEN_USER_HOME="${MAVEN_USER_HOME:-$HOME/.m2}" \
    JAVA_HOME="${JAVA_HOME:?Select Java 21}" T11_PORT="$T11_PORT" bash -c '
    read -r SPRING_DATASOURCE_PASSWORD
    export SPRING_DATASOURCE_PASSWORD
    exec ./mvnw -B -ntp -Dtest=PostgreSqlIT clean test
'
