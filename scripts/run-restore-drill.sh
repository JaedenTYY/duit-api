#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(CDPATH='' cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(CDPATH='' cd -- "${SCRIPT_DIR}/.." && pwd)"
# shellcheck source=lib/backup-common.sh
source "${SCRIPT_DIR}/lib/backup-common.sh"
load_recovery_tool_lock "${SCRIPT_DIR}"

POSTGRES_IMAGE="timescale/timescaledb-ha:pg16.13-ts2.26.4@sha256:64634f33b19b2505176d6df95b879c078939b1fa3af5df3d8391dd26aaea3478"
REDIS_IMAGE="redis:7.2-alpine@sha256:05a97a479bc73de66f087dc05b569010772880f778cc8671fa6b8aadee32e5c6"
RESTORE_DRILL_API_IMAGE="${RESTORE_DRILL_API_IMAGE:-duit-api:restore-drill}"
RESTORE_DRILL_RUN_ID="${RESTORE_DRILL_RUN_ID:-$(date -u +%H%M%S)-$$}"
RESTORE_DRILL_REPORT_ROOT="${RESTORE_DRILL_REPORT_ROOT:-${PROJECT_DIR}/build/reports/recovery/drill}"
RESTORE_DRILL_KEEP_ARTIFACTS="${RESTORE_DRILL_KEEP_ARTIFACTS:-false}"
RESTORE_DRILL_JDBC_HOST="${RESTORE_DRILL_JDBC_HOST:-127.0.0.1}"

[[ "${RESTORE_DRILL_RUN_ID}" =~ ^[a-z0-9-]+$ ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
[[ "${RESTORE_DRILL_KEEP_ARTIFACTS}" =~ ^(true|false)$ ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
[[ "${RESTORE_DRILL_JDBC_HOST}" =~ ^[a-zA-Z0-9.-]+$ ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
require_command docker
require_command openssl
verify_recovery_tool_versions

network="duit-restore-${RESTORE_DRILL_RUN_ID}"
source_postgres="duit-restore-source-pg-${RESTORE_DRILL_RUN_ID}"
source_redis="duit-restore-source-redis-${RESTORE_DRILL_RUN_ID}"
source_api="duit-restore-source-api-${RESTORE_DRILL_RUN_ID}"
target_postgres="duit-restore-target-pg-${RESTORE_DRILL_RUN_ID}"
target_redis="duit-restore-target-redis-${RESTORE_DRILL_RUN_ID}"
source_volume="duit-restore-source-data-${RESTORE_DRILL_RUN_ID}"
target_volume="duit-restore-target-data-${RESTORE_DRILL_RUN_ID}"
drill_root="${RESTORE_DRILL_REPORT_ROOT}/${RESTORE_DRILL_RUN_ID}"
backup_root="${drill_root}/artifacts"
plaintext_staging_root="${drill_root}/plaintext-staging"
key_root="${drill_root}/keys"
report_path="${drill_root}/restore-drill-report.json"
started_epoch="$(date -u +%s)"
source_destroyed=false

cleanup_container() {
    local name="$1"
    docker inspect "${name}" >/dev/null 2>&1 && docker rm --force "${name}" >/dev/null 2>&1 || true
}

cleanup_volume() {
    local name="$1"
    docker volume inspect "${name}" >/dev/null 2>&1 && docker volume rm "${name}" >/dev/null 2>&1 || true
}

cleanup() {
    local exit_code=$?
    for container in "${source_api}" "${source_postgres}" "${source_redis}" "${target_postgres}" "${target_redis}"; do
        cleanup_container "${container}"
    done
    cleanup_volume "${source_volume}"
    cleanup_volume "${target_volume}"
    docker network inspect "${network}" >/dev/null 2>&1 && docker network rm "${network}" >/dev/null 2>&1 || true
    if [[ "${RESTORE_DRILL_KEEP_ARTIFACTS}" != true && -d "${key_root}" && ! -L "${key_root}" ]]; then
        rm -rf -- "${key_root:?}"
    fi
    exit "${exit_code}"
}
trap cleanup EXIT

ensure_private_directory "${RESTORE_DRILL_REPORT_ROOT}"
[[ ! -e "${drill_root}" ]] || recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
mkdir -- "${drill_root}"
chmod 0700 -- "${drill_root}"
ensure_private_directory "${backup_root}"
ensure_private_directory "${plaintext_staging_root}"
ensure_private_directory "${key_root}"

database_password="$(openssl rand -hex 24)"
RESTORE_DRILL_JWT_SECRET="$(openssl rand -hex 32)"
RESTORE_DRILL_REFRESH_SECRET="$(openssl rand -hex 32)"
RESTORE_DRILL_RETRY_KEY="$(openssl rand -base64 32 | tr -d '\n')"
export RESTORE_DRILL_JWT_SECRET RESTORE_DRILL_REFRESH_SECRET RESTORE_DRILL_RETRY_KEY

openssl genpkey -algorithm ED25519 -out "${key_root}/manifest-signing-private.pem" >/dev/null 2>&1
openssl pkey -in "${key_root}/manifest-signing-private.pem" -pubout \
    -out "${key_root}/manifest-signing-public.pem" >/dev/null 2>&1
age-keygen -o "${key_root}/archive-identity.txt" >/dev/null 2>&1
age-keygen -y "${key_root}/archive-identity.txt" > "${key_root}/archive-recipient.txt"
chmod 0600 "${key_root}"/*

docker network create --label "duit.recovery.drill=${RESTORE_DRILL_RUN_ID}" "${network}" >/dev/null
docker volume create --label "duit.recovery.drill=${RESTORE_DRILL_RUN_ID}" "${source_volume}" >/dev/null
docker run --detach \
    --name "${source_postgres}" \
    --network "${network}" \
    --env POSTGRES_DB=duit \
    --env POSTGRES_USER=duit \
    --env "POSTGRES_PASSWORD=${database_password}" \
    --volume "${source_volume}:/home/postgres/pgdata/data" \
    "${POSTGRES_IMAGE}" >/dev/null
docker run --detach \
    --name "${source_redis}" \
    --network "${network}" \
    "${REDIS_IMAGE}" redis-server --save '' --appendonly no >/dev/null

for attempt in {1..60}; do
    if docker exec "${source_postgres}" pg_isready -U duit -d duit >/dev/null 2>&1 \
        && [[ "$(docker exec "${source_redis}" redis-cli ping 2>/dev/null)" == PONG ]]; then
        break
    fi
    [[ "${attempt}" -lt 60 ]] || recovery_fail "${DUIT_STAGE_PREFLIGHT}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
    sleep 2
done

docker run --detach \
    --name "${source_api}" \
    --network "${network}" \
    --env SPRING_PROFILES_ACTIVE=prod \
    --env "DATABASE_URL=r2dbc:postgresql://${source_postgres}:5432/duit" \
    --env "JDBC_DATABASE_URL=jdbc:postgresql://${source_postgres}:5432/duit" \
    --env DATABASE_USER=duit \
    --env "DATABASE_PASSWORD=${database_password}" \
    --env "REDIS_HOST=${source_redis}" \
    --env REDIS_PORT=6379 \
    --env "JWT_SECRET=${RESTORE_DRILL_JWT_SECRET}" \
    --env JWT_EXPIRY=900 \
    --env JWT_ISSUER=https://restore-drill.example.test \
    --env JWT_AUDIENCE=duit-restore-drill \
    --env "REFRESH_SESSION_KEY_SECRET=${RESTORE_DRILL_REFRESH_SECRET}" \
    --env "REFRESH_RETRY_ENCRYPTION_KEY=${RESTORE_DRILL_RETRY_KEY}" \
    --env REFRESH_COOKIE_NAME=__Host-duit-refresh \
    --env REFRESH_COOKIE_SECURE=true \
    --env REFRESH_COOKIE_SAME_SITE=None \
    --env RATE_LIMIT_ENABLED=false \
    --env CORS_ALLOWED_ORIGINS=https://restore-drill.example.test \
    --env OCR_PROVIDER=mock \
    --env AI_PROVIDER=mock \
    --env APP_MOCK_AI=true \
    --env STATEMENT_PROVIDER=mock \
    --env GMAIL_PROVIDER=mock \
    "${RESTORE_DRILL_API_IMAGE}" >/dev/null

for attempt in {1..90}; do
    if docker exec "${source_api}" curl --fail --silent http://127.0.0.1:8080/actuator/health >/dev/null 2>&1; then
        break
    fi
    [[ "${attempt}" -lt 90 ]] || recovery_fail "${DUIT_STAGE_PREFLIGHT}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
    sleep 2
done
[[ "$(postgres_exec "${source_postgres}" duit duit \
    "SELECT string_agg(version, ',' ORDER BY installed_rank) FROM flyway_schema_history WHERE success;")" == \
    1,2,3,4,5,6,7,8,9,10,11,11.1,11.2 ]] || recovery_fail "${DUIT_STAGE_PREFLIGHT}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
docker exec -i "${source_postgres}" psql --username=duit --dbname=duit \
    --no-password --set=ON_ERROR_STOP=1 < "${SCRIPT_DIR}/tests/fixtures/restore-drill-seed.sql" >/dev/null

backup_started="$(date -u +%s)"
BACKUP_ROOT="${backup_root}" \
BACKUP_STAGING_ROOT="${plaintext_staging_root}" \
BACKUP_LOCK_PATH="${backup_root}/.recovery-operation.lock" \
BACKUP_SOURCE_ENVIRONMENT=ci-synthetic \
BACKUP_SOURCE_CONTAINER="${source_postgres}" \
BACKUP_DATABASE=duit \
BACKUP_DATABASE_USER=duit \
BACKUP_AGE_RECIPIENT_FILE="${key_root}/archive-recipient.txt" \
BACKUP_SIGNING_PRIVATE_KEY="${key_root}/manifest-signing-private.pem" \
BACKUP_SIGNING_PUBLIC_KEY="${key_root}/manifest-signing-public.pem" \
BACKUP_APPLICATION_COMMIT="${GITHUB_SHA:-local-synthetic}" \
BACKUP_APPLICATION_VERSION=restore-drill \
BACKUP_SAFETY_RESERVE_BYTES=1073741824 \
BACKUP_METRICS_FILE="${drill_root}/backup.prom" \
"${SCRIPT_DIR}/backup-postgres.sh" >/dev/null
backup_finished="$(date -u +%s)"
backup_id="$(tr -d '\n' < "${backup_root}/last-successful-backup-id")"
assert_backup_id "${backup_id}"
generation_directory="${backup_root}/${backup_id}"
marker_path="${generation_directory}/${backup_id}.complete.json"

BACKUP_ROOT="${backup_root}" \
BACKUP_LOCK_PATH="${backup_root}/.recovery-operation.lock" \
BACKUP_SIGNING_PUBLIC_KEY="${key_root}/manifest-signing-public.pem" \
"${SCRIPT_DIR}/verify-postgres-backup.sh" "${generation_directory}" "${marker_path}" >/dev/null

docker rm --force "${source_api}" >/dev/null
if docker inspect --type container "${source_api}" >/dev/null 2>&1; then
    recovery_fail "${DUIT_STAGE_RESTORE}" validation "${DUIT_EXIT_VALIDATION}"
fi
docker rm --force "${source_postgres}" >/dev/null
if docker inspect --type container "${source_postgres}" >/dev/null 2>&1; then
    recovery_fail "${DUIT_STAGE_RESTORE}" validation "${DUIT_EXIT_VALIDATION}"
fi
docker volume rm "${source_volume}" >/dev/null
if docker volume inspect "${source_volume}" >/dev/null 2>&1; then
    recovery_fail "${DUIT_STAGE_RESTORE}" validation "${DUIT_EXIT_VALIDATION}"
fi
docker rm --force "${source_redis}" >/dev/null
source_destroyed=true

docker volume create --label "duit.recovery.drill=${RESTORE_DRILL_RUN_ID}" "${target_volume}" >/dev/null
docker run --detach \
    --name "${target_postgres}" \
    --network "${network}" \
    --publish 127.0.0.1::5432 \
    --env POSTGRES_DB=postgres \
    --env POSTGRES_USER=duit \
    --env "POSTGRES_PASSWORD=${database_password}" \
    --volume "${target_volume}:/home/postgres/pgdata/data" \
    "${POSTGRES_IMAGE}" >/dev/null
docker run --detach \
    --name "${target_redis}" \
    --network "${network}" \
    "${REDIS_IMAGE}" redis-server --save '' --appendonly no >/dev/null
stable_readiness_count=0
for attempt in {1..90}; do
    if docker exec "${target_postgres}" pg_isready -U duit -d postgres >/dev/null 2>&1 \
        && postgres_exec "${target_postgres}" duit postgres "SELECT 1;" >/dev/null 2>&1 \
        && [[ "$(docker exec "${target_redis}" redis-cli ping 2>/dev/null)" == PONG ]]; then
        stable_readiness_count=$((stable_readiness_count + 1))
        [[ "${stable_readiness_count}" -ge 3 ]] && break
    else
        stable_readiness_count=0
    fi
    [[ "${attempt}" -lt 90 ]] || recovery_fail "${DUIT_STAGE_TARGET_VALIDATION}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
    sleep 2
done
[[ "$(docker exec "${target_redis}" redis-cli dbsize)" == 0 ]] || \
    recovery_fail "${DUIT_STAGE_TARGET_VALIDATION}" safety "${DUIT_EXIT_SAFETY}"

target_fingerprint="$(postgres_exec "${target_postgres}" duit postgres \
    "SELECT system_identifier::text FROM pg_control_system();")"
target_host_port="$(docker port "${target_postgres}" 5432/tcp | awk -F: 'NR == 1 {print $NF}')"
require_uint target_host_port "${target_host_port}"

export RESTORE_DRILL_API_IMAGE RESTORE_DRILL_NETWORK="${network}"
export RESTORE_DRILL_REDIS_CONTAINER="${target_redis}" RESTORE_DRILL_RUN_ID
export RESTORE_TARGET_USER=duit RESTORE_DATABASE_PASSWORD="${database_password}"

set +e
RESTORE_SIGNING_PUBLIC_KEY="${key_root}/manifest-signing-public.pem" \
RESTORE_AGE_IDENTITY_FILE="${key_root}/archive-identity.txt" \
RESTORE_TARGET_CONTAINER="${target_postgres}" \
RESTORE_TARGET_USER=duit \
RESTORE_TARGET_DATABASE=duit_restored \
RESTORE_TARGET_ENVIRONMENT=ci \
RESTORE_TARGET_SOCKET=/var/run/postgresql \
RESTORE_TARGET_PORT=5432 \
RESTORE_EXPECTED_CLUSTER_FINGERPRINT=1 \
RESTORE_TARGET_MODE=create \
RESTORE_DESTRUCTIVE_CONFIRMATION=RESTORE-duit_restored \
RESTORE_DATABASE_PASSWORD="${database_password}" \
RESTORE_JDBC_URL="jdbc:postgresql://${RESTORE_DRILL_JDBC_HOST}:${target_host_port}/duit_restored" \
RESTORE_ASSERTIONS_SQL="${SCRIPT_DIR}/tests/fixtures/restore-drill-assertions.sql" \
RESTORE_SMOKE_COMMAND="${SCRIPT_DIR}/tests/restore-api-smoke.sh" \
RESTORE_REPORT_ROOT="${drill_root}" \
RESTORE_STAGING_ROOT="${plaintext_staging_root}" \
RESTORE_METRICS_FILE="${drill_root}/negative-target.prom" \
RESTORE_LOCK_PATH="${backup_root}/.recovery-operation.lock" \
RESTORE_SAFETY_RESERVE_BYTES=1073741824 \
"${SCRIPT_DIR}/restore-postgres.sh" "${generation_directory}" "${marker_path}" >/dev/null 2>&1
wrong_target_exit=$?
set -e
rm -f -- "${drill_root}/negative-target.prom"
[[ "${wrong_target_exit}" == "${DUIT_EXIT_SAFETY}" ]] || \
    recovery_fail "${DUIT_STAGE_TARGET_VALIDATION}" validation "${DUIT_EXIT_VALIDATION}"

restore_started="$(date -u +%s)"
RESTORE_SIGNING_PUBLIC_KEY="${key_root}/manifest-signing-public.pem" \
RESTORE_AGE_IDENTITY_FILE="${key_root}/archive-identity.txt" \
RESTORE_TARGET_CONTAINER="${target_postgres}" \
RESTORE_TARGET_USER=duit \
RESTORE_TARGET_DATABASE=duit_restored \
RESTORE_TARGET_ENVIRONMENT=ci \
RESTORE_TARGET_SOCKET=/var/run/postgresql \
RESTORE_TARGET_PORT=5432 \
RESTORE_EXPECTED_CLUSTER_FINGERPRINT="${target_fingerprint}" \
RESTORE_TARGET_MODE=create \
RESTORE_DESTRUCTIVE_CONFIRMATION=RESTORE-duit_restored \
RESTORE_DATABASE_PASSWORD="${database_password}" \
RESTORE_JDBC_URL="jdbc:postgresql://${RESTORE_DRILL_JDBC_HOST}:${target_host_port}/duit_restored" \
RESTORE_ASSERTIONS_SQL="${SCRIPT_DIR}/tests/fixtures/restore-drill-assertions.sql" \
RESTORE_SMOKE_COMMAND="${SCRIPT_DIR}/tests/restore-api-smoke.sh" \
RESTORE_REPORT_ROOT="${drill_root}" \
RESTORE_STAGING_ROOT="${plaintext_staging_root}" \
RESTORE_LOCK_PATH="${backup_root}/.recovery-operation.lock" \
RESTORE_SAFETY_RESERVE_BYTES=1073741824 \
"${SCRIPT_DIR}/restore-postgres.sh" "${generation_directory}" "${marker_path}" >/dev/null
restore_finished="$(date -u +%s)"

staging_report_root="${drill_root}/staging-restore"
ensure_private_directory "${staging_report_root}"
smoke_sentinel="${drill_root}/staging-smoke-was-invoked"
set +e
RESTORE_SMOKE_SENTINEL="${smoke_sentinel}" \
RESTORE_SIGNING_PUBLIC_KEY="${key_root}/manifest-signing-public.pem" \
RESTORE_AGE_IDENTITY_FILE="${key_root}/archive-identity.txt" \
RESTORE_TARGET_CONTAINER="${target_postgres}" \
RESTORE_TARGET_USER=duit \
RESTORE_TARGET_DATABASE=duit_staging \
RESTORE_TARGET_ENVIRONMENT=staging \
RESTORE_TARGET_SOCKET=/var/run/postgresql \
RESTORE_TARGET_PORT=5432 \
RESTORE_EXPECTED_CLUSTER_FINGERPRINT="${target_fingerprint}" \
RESTORE_TARGET_MODE=create \
RESTORE_DESTRUCTIVE_CONFIRMATION=RESTORE-duit_staging \
RESTORE_DATABASE_PASSWORD="${database_password}" \
RESTORE_JDBC_URL="jdbc:postgresql://${RESTORE_DRILL_JDBC_HOST}:${target_host_port}/duit_staging" \
RESTORE_ASSERTIONS_SQL="${SCRIPT_DIR}/tests/fixtures/restore-drill-assertions.sql" \
RESTORE_SMOKE_COMMAND="${SCRIPT_DIR}/tests/sentinel-smoke.sh" \
RESTORE_REPORT_ROOT="${staging_report_root}" \
RESTORE_STAGING_ROOT="${plaintext_staging_root}" \
RESTORE_LOCK_PATH="${backup_root}/.recovery-operation.lock" \
RESTORE_SAFETY_RESERVE_BYTES=1073741824 \
"${SCRIPT_DIR}/restore-postgres.sh" "${generation_directory}" "${marker_path}" >/dev/null 2>&1
staging_restore_exit=$?
set -e
[[ "${staging_restore_exit}" == "${DUIT_EXIT_PRIVACY_BLOCKED}" ]] || \
    recovery_fail "${DUIT_STAGE_PRIVACY_RECONCILIATION}" validation "${DUIT_EXIT_VALIDATION}"
[[ ! -e "${smoke_sentinel}" ]] || \
    recovery_fail "${DUIT_STAGE_PRIVACY_RECONCILIATION}" validation "${DUIT_EXIT_VALIDATION}"
staging_restore_report="${staging_report_root}/${backup_id}.restore.json"
jq --exit-status '
  .status == "database_recovery_passed" and
  .database_recovery_passed and
  .privacy_reconciliation == "blocked" and
  (.production_service_exposure | not) and
  .exit_code == 50
' "${staging_restore_report}" >/dev/null || \
    recovery_fail "${DUIT_STAGE_PRIVACY_RECONCILIATION}" validation "${DUIT_EXIT_VALIDATION}"

manifest_flyway_history="$(jq -r '[.database.flyway_history[] | (.version + ":" + (.checksum | tostring))] | join(",")' \
    "${generation_directory}/${backup_id}.manifest.json")"
target_server_version_num="$(postgres_exec "${target_postgres}" duit postgres "SHOW server_version_num;")"
wrong_jdbc_output="${drill_root}/wrong-jdbc-target.out"
set +e
RECOVERY_JDBC_URL="jdbc:postgresql://${RESTORE_DRILL_JDBC_HOST}:${target_host_port}/duit_staging" \
RECOVERY_JDBC_USER=duit \
RECOVERY_JDBC_PASSWORD="${database_password}" \
RECOVERY_EXPECTED_DATABASE=duit_restored \
RECOVERY_EXPECTED_CLUSTER_FINGERPRINT="${target_fingerprint}" \
RECOVERY_EXPECTED_SERVER_MAJOR="$((target_server_version_num / 10000))" \
RECOVERY_EXPECTED_FLYWAY_HISTORY="${manifest_flyway_history}" \
"${PROJECT_DIR}/gradlew" --no-daemon --quiet recoveryFlywayValidate >"${wrong_jdbc_output}" 2>&1
wrong_jdbc_exit=$?
set -e
[[ "${wrong_jdbc_exit}" -ne 0 ]] || \
    recovery_fail "${DUIT_STAGE_TARGET_VALIDATION}" validation "${DUIT_EXIT_VALIDATION}"
grep -Fq '{"schema_version":1,"stage":"target_validation","status":"failed","category":"safety","exit_code":43}' \
    "${wrong_jdbc_output}" || \
    recovery_fail "${DUIT_STAGE_TARGET_VALIDATION}" validation "${DUIT_EXIT_VALIDATION}"
rm -f -- "${wrong_jdbc_output}"

[[ "${source_destroyed}" == true ]] || recovery_fail "${DUIT_STAGE_COMPLETE}" validation "${DUIT_EXIT_VALIDATION}"
[[ "$(docker exec "${target_redis}" redis-cli dbsize)" == 0 ]] || \
    recovery_fail "${DUIT_STAGE_COMPLETE}" validation "${DUIT_EXIT_VALIDATION}"
if find "${plaintext_staging_root}" -maxdepth 1 -type f \
    \( -name 'duit-backup-plaintext-*.dump.partial' -o -name 'duit-restore-plaintext-*.dump.partial' \) \
    -print -quit | grep -q .; then
    recovery_fail "${DUIT_STAGE_COMPLETE}" validation "${DUIT_EXIT_VALIDATION}"
fi

completed_epoch="$(date -u +%s)"
raw_report="${report_path}.raw"
jq --null-input \
    --arg backup_id "${backup_id}" \
    --arg completed_at "$(date -u +'%Y-%m-%dT%H:%M:%SZ')" \
    --argjson backup_duration "$((backup_finished - backup_started))" \
    --argjson restore_duration "$((restore_finished - restore_started))" \
    --argjson total_duration "$((completed_epoch - started_epoch))" \
    '{
      schema_version: 1,
      status: "passed",
      backup_id: $backup_id,
      completed_at_utc: $completed_at,
      data_classification: "synthetic-only",
      source_database_destroyed_before_restore: true,
      backup_duration_seconds: $backup_duration,
      restore_duration_seconds: $restore_duration,
      total_duration_seconds: $total_duration,
      flyway_validation: "passed-v1-v11.2",
      extension_validation: "passed",
      table_assertions: 22,
      user_isolation_assertions: 2,
      shared_data_assertions: 2,
      application_smoke: "passed",
      wrong_cluster_fingerprint_rejected: true,
      wrong_jdbc_database_rejected: true,
      staging_smoke_blocked_by_privacy_gate: true,
      plaintext_staging_empty: true,
      redis_recovery: "fresh-empty-state",
      privacy_reconciliation: "synthetic-not-applicable",
      production_service_exposure: false,
      failure_category: "none"
    }' > "${raw_report}"
canonicalize_json "${raw_report}" "${report_path}"
rm -f -- "${raw_report}"

drill_metrics="${drill_root}/restore-drill.prom"
{
    printf 'duit_restore_drill_last_success_timestamp_seconds %s\n' "${completed_epoch}"
    printf 'duit_restore_drill_duration_seconds %s\n' "$((restore_finished - restore_started))"
    printf 'duit_restore_drill_last_success 1\n'
    printf 'duit_restore_drill_failure_reason{reason="none"} 0\n'
} > "${drill_metrics}"
chmod 0640 "${drill_metrics}"

recovery_event "${DUIT_STAGE_COMPLETE}" passed none 0
printf '%s\n' "${report_path}"
