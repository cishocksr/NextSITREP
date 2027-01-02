#!/usr/bin/env bash
# Disposable PostgreSQL 15 only. No Compose project, host data mounts or external DB URL.
set -euo pipefail
cd "$(dirname "$0")/../../backend"
image=postgres:15-alpine@sha256:3d0f7584ed7d04e27fa050d6683a74746608faf21f202be78460d679cc56461f
admin=$(openssl rand -hex 32)
migrator=$(openssl rand -hex 32)
runtime=$(openssl rand -hex 32)
container=$(POSTGRES_PASSWORD="$admin" docker run --detach --rm --tmpfs /var/lib/postgresql/data:rw,size=256m \
    --publish 127.0.0.1::5432 --env POSTGRES_PASSWORD --env POSTGRES_USER=t11_admin \
    --env POSTGRES_DB=t11 "$image")
trap 'docker stop --timeout 10 "$container" >/dev/null' EXIT
trap 'exit 1' INT TERM

for ((i=0; i<60; i++)); do
    if docker exec "$container" pg_isready -q -h 127.0.0.1 -U t11_admin -d t11; then
        break
    fi
    sleep 1
done
docker exec "$container" pg_isready -h 127.0.0.1 -U t11_admin -d t11
port=$(docker port "$container" 5432/tcp)
[[ $port =~ ^127\.0\.0\.1:([0-9]+)$ ]]
T11_PORT="${BASH_REMATCH[1]}"

admin_sql() {
    docker exec -i "$container" psql -X -q -v ON_ERROR_STOP=1 -U t11_admin "$@"
}
admin_sql -d t11 < ../scripts/database/roles.sql
# psql hashes each password client-side. Never put the value in SQL or process arguments.
printf '%s\n%s\n' "$migrator" "$migrator" | admin_sql -d t11 -c '\password nextsitrep_migrator'
printf '%s\n%s\n' "$runtime" "$runtime" | admin_sql -d t11 -c '\password nextsitrep_runtime'
for db in t11 t11_upgrade t31_collision t15_pending t15_invalid; do
    if [[ $db != t11 ]]; then
        docker exec "$container" createdb -U t11_admin "$db"
    fi
    admin_sql -d "$db" < ../scripts/database/provision.sql
done

# Guard console output before releasing it to CI. Inspect only this run's reports and container.
check_output() {
    if [[ $1 == *"$admin"* || $1 == *"$migrator"* || $1 == *"$runtime"* ]]; then
        echo "Disposable credential in test output" >&2
        exit 1
    fi
}

# One Maven process per role. Neither receives admin or the other role's password.
run_phase() {
    local output result=0
    output=$(printf '%s\n' "$1" | env -i HOME="$HOME" PATH="$PATH" \
        MAVEN_USER_HOME="${MAVEN_USER_HOME:-$HOME/.m2}" JAVA_HOME="${JAVA_HOME:?Select Java 21}" \
        T11_PORT="$T11_PORT" bash -ec '
        read -r "$1"
        export "$1"
        shift
        exec ./mvnw -B -ntp "$@"
    ' bash "${@:2}" 2>&1) || result=$?
    check_output "$output"
    printf '%s\n' "$output"
    return "$result"
}
run_phase "$migrator" T15_MIGRATION_PASSWORD -Dtest=PostgreSqlMigrationIT clean test
run_phase "$runtime" SPRING_DATASOURCE_PASSWORD -Dtest=PostgreSqlIT test
for report in target/surefire-reports/*PostgreSql*; do
    check_output "$(<"$report")"
done
server_output=$(docker logs "$container" 2>&1)
check_output "$server_output"
echo "No disposable credentials found in Maven output, Surefire reports or PostgreSQL logs."
