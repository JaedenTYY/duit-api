#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

SCRIPT_DIR="$(CDPATH='' cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(CDPATH='' cd -- "${SCRIPT_DIR}/.." && pwd)"
# shellcheck source=lib/backup-common.sh
source "${SCRIPT_DIR}/lib/backup-common.sh"
load_recovery_tool_lock "${SCRIPT_DIR}"

generation_directory="${1:-${RESTORE_GENERATION_DIRECTORY:-}}"
marker_path="${2:-${RESTORE_COMPLETION_MARKER:-}}"
RESTORE_SIGNING_PUBLIC_KEY="${RESTORE_SIGNING_PUBLIC_KEY:-${BACKUP_SIGNING_PUBLIC_KEY:-}}"
RESTORE_AGE_IDENTITY_FILE="${RESTORE_AGE_IDENTITY_FILE:-}"
RESTORE_TARGET_CONTAINER="${RESTORE_TARGET_CONTAINER:-}"
RESTORE_TARGET_USER="${RESTORE_TARGET_USER:-duit}"
RESTORE_TARGET_DATABASE="${RESTORE_TARGET_DATABASE:-}"
RESTORE_TARGET_ENVIRONMENT="${RESTORE_TARGET_ENVIRONMENT:-}"
RESTORE_TARGET_SOCKET="${RESTORE_TARGET_SOCKET:-/var/run/postgresql}"
RESTORE_TARGET_PORT="${RESTORE_TARGET_PORT:-5432}"
RESTORE_EXPECTED_CLUSTER_FINGERPRINT="${RESTORE_EXPECTED_CLUSTER_FINGERPRINT:-}"
RESTORE_TARGET_MODE="${RESTORE_TARGET_MODE:-create}"
RESTORE_DESTRUCTIVE_CONFIRMATION="${RESTORE_DESTRUCTIVE_CONFIRMATION:-}"
RESTORE_DATABASE_PASSWORD="${RESTORE_DATABASE_PASSWORD:-}"
RESTORE_JDBC_URL="${RESTORE_JDBC_URL:-}"
RESTORE_SMOKE_COMMAND="${RESTORE_SMOKE_COMMAND:-}"
RESTORE_ASSERTIONS_SQL="${RESTORE_ASSERTIONS_SQL:-}"
RESTORE_DECRYPT_BOUND_PERCENT="${RESTORE_DECRYPT_BOUND_PERCENT:-110}"
RESTORE_DATABASE_EXPANSION_PERCENT="${RESTORE_DATABASE_EXPANSION_PERCENT:-150}"
RESTORE_ARCHIVE_EXPANSION_PERCENT="${RESTORE_ARCHIVE_EXPANSION_PERCENT:-500}"
RESTORE_SAFETY_RESERVE_BYTES="${RESTORE_SAFETY_RESERVE_BYTES:-5368709120}"
RESTORE_REPORT_ROOT="${RESTORE_REPORT_ROOT:-${PROJECT_DIR}/build/reports/recovery}"
RESTORE_STAGING_ROOT="${RESTORE_STAGING_ROOT:-${TMPDIR:-/tmp}/duit-recovery-restore-staging}"
RESTORE_METRICS_FILE="${RESTORE_METRICS_FILE:-${RESTORE_REPORT_ROOT}/duit-restore.prom}"
RESTORE_LOCK_PATH="${RESTORE_LOCK_PATH:-$(dirname -- "${generation_directory:-.}")/.recovery-operation.lock}"
RESTORE_LOCK_WAIT_SECONDS="${RESTORE_LOCK_WAIT_SECONDS:-30}"

started_epoch="$(date -u +%s)"
decrypted_archive=
target_created_by_operation=0
database_recovery_passed=0
restore_operation_id=
restore_report=
current_stage="${DUIT_STAGE_PREFLIGHT}"
failure_category=none
archive_toc=
filtered_toc=
container_restore_list=
runtime_age_sha256=unknown
runtime_jq_sha256=unknown
runtime_pg_restore_sha256=unknown

write_restore_report() {
    local status="$1"
    local category="$2"
    local exposure="$3"
    local privacy_status="$4"
    local exit_code="$5"
    local completed_epoch duration raw_report

    [[ -n "${restore_report}" ]] || return 0
    completed_epoch="$(date -u +%s)"
    duration="$((completed_epoch - started_epoch))"
    raw_report="${restore_report}.raw.$$"
    jq --null-input \
        --arg backup_id "${VERIFIED_BACKUP_ID:-unknown}" \
        --arg operation_id "${restore_operation_id:-unknown}" \
        --arg status "${status}" \
        --arg stage "${current_stage}" \
        --arg category "${category}" \
        --arg target_environment "${RESTORE_TARGET_ENVIRONMENT:-unknown}" \
        --arg target_database "${RESTORE_TARGET_DATABASE:-unknown}" \
        --arg target_socket "${RESTORE_TARGET_SOCKET:-unknown}" \
        --arg target_port "${RESTORE_TARGET_PORT:-unknown}" \
        --arg cluster_fingerprint "${RESTORE_EXPECTED_CLUSTER_FINGERPRINT:-unknown}" \
        --arg age_binary_sha256 "${runtime_age_sha256}" \
        --arg jq_binary_sha256 "${runtime_jq_sha256}" \
        --arg pg_restore_binary_sha256 "${runtime_pg_restore_sha256}" \
        --arg privacy_status "${privacy_status}" \
        --argjson duration "${duration}" \
        --argjson exposure "${exposure}" \
        --argjson created "${target_created_by_operation}" \
        --argjson database_passed "${database_recovery_passed}" \
        --argjson exit_code "${exit_code}" \
        '{
          schema_version: 1,
          backup_id: $backup_id,
          restore_operation_id: $operation_id,
          status: $status,
          final_stage: $stage,
          failure_category: $category,
          exit_code: $exit_code,
          elapsed_seconds: $duration,
          target: {
            environment: $target_environment,
            database: $target_database,
            socket: $target_socket,
            port: $target_port,
            cluster_fingerprint: $cluster_fingerprint,
            created_by_current_operation: ($created == 1)
          },
          database_recovery_passed: ($database_passed == 1),
          runtime_tools: {
            age_binary_sha256: $age_binary_sha256,
            jq_binary_sha256: $jq_binary_sha256,
            pg_restore_binary_sha256: $pg_restore_binary_sha256
          },
          privacy_reconciliation: $privacy_status,
          production_service_exposure: $exposure
        }' > "${raw_report}"
    canonicalize_json "${raw_report}" "${restore_report}"
    rm -f -- "${raw_report}"
    local metric_tmp="${restore_report}.prom.$$"
    {
        printf 'duit_restore_last_event_timestamp_seconds %s\n' "${completed_epoch}"
        printf 'duit_restore_duration_seconds %s\n' "${duration}"
        printf 'duit_restore_database_recovery_success %s\n' "${database_recovery_passed}"
        if [[ "${privacy_status}" == blocked ]]; then
            printf 'duit_recovery_privacy_reconciliation_status 0\n'
        else
            printf 'duit_recovery_privacy_reconciliation_status 1\n'
        fi
        printf 'duit_recovery_production_exposure_enabled 0\n'
        printf 'duit_restore_failure_reason{reason="%s"} %s\n' "${category}" "$([[ "${status}" == failed ]] && printf 1 || printf 0)"
    } > "${metric_tmp}"
    merge_prometheus_metric_file "${RESTORE_METRICS_FILE}" "${metric_tmp}"
    rm -f -- "${metric_tmp}"
}

cleanup() {
    local exit_code=$?
    if [[ -n "${decrypted_archive}" ]]; then
        safe_remove_owned_regular "${RESTORE_STAGING_ROOT}" "${decrypted_archive}" || true
    fi
    [[ -z "${archive_toc}" ]] || rm -f -- "${archive_toc}"
    [[ -z "${filtered_toc}" ]] || rm -f -- "${filtered_toc}"
    if [[ -n "${container_restore_list}" && -n "${RESTORE_TARGET_CONTAINER}" ]]; then
        docker exec --user root "${RESTORE_TARGET_CONTAINER}" rm -f -- "${container_restore_list}" >/dev/null 2>&1 || true
    fi
    if [[ "${exit_code}" -ne 0 && "${database_recovery_passed}" -eq 0 && "${target_created_by_operation}" -eq 1 ]]; then
        docker exec "${RESTORE_TARGET_CONTAINER}" dropdb \
            --username="${RESTORE_TARGET_USER}" --if-exists --force "${RESTORE_TARGET_DATABASE}" >/dev/null 2>&1 || true
    fi
    if [[ "${exit_code}" -ne 0 && "${exit_code}" -ne "${DUIT_EXIT_PRIVACY_BLOCKED}" ]]; then
        write_restore_report failed "${failure_category}" false blocked "${exit_code}" || true
    fi
    release_recovery_lock
    exit "${exit_code}"
}
trap cleanup EXIT

fail_restore() {
    current_stage="$1"
    failure_category="$2"
    recovery_fail "$1" "$2" "$3"
}

[[ -n "${generation_directory}" && -n "${marker_path}" ]] || \
    fail_restore "${DUIT_STAGE_PREFLIGHT}" usage "${DUIT_EXIT_USAGE}"
for value in RESTORE_DECRYPT_BOUND_PERCENT RESTORE_DATABASE_EXPANSION_PERCENT RESTORE_ARCHIVE_EXPANSION_PERCENT RESTORE_SAFETY_RESERVE_BYTES RESTORE_TARGET_PORT; do
    require_uint "${value}" "${!value}"
done
[[ "${RESTORE_TARGET_DATABASE}" =~ ^[a-z][a-z0-9_]{0,62}$ ]] || \
    fail_restore "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
[[ "${RESTORE_TARGET_USER}" =~ ^[a-zA-Z_][a-zA-Z0-9_]{0,62}$ ]] || \
    fail_restore "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
[[ "${RESTORE_TARGET_ENVIRONMENT}" =~ ^(ci|development|staging|production)$ ]] || \
    fail_restore "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
[[ "${RESTORE_TARGET_MODE}" =~ ^(create|explicit-empty)$ ]] || \
    fail_restore "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
[[ -n "${RESTORE_TARGET_CONTAINER}" && -n "${RESTORE_EXPECTED_CLUSTER_FINGERPRINT}" ]] || \
    fail_restore "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
require_uint RESTORE_EXPECTED_CLUSTER_FINGERPRINT "${RESTORE_EXPECTED_CLUSTER_FINGERPRINT}"
require_regular_file "${RESTORE_SIGNING_PUBLIC_KEY}"
require_owner_only_file "${RESTORE_AGE_IDENTITY_FILE}"
if [[ "${RESTORE_TARGET_ENVIRONMENT}" =~ ^(ci|development)$ ]]; then
    require_regular_file "${RESTORE_SMOKE_COMMAND}"
fi
[[ -z "${RESTORE_ASSERTIONS_SQL}" ]] || require_regular_file "${RESTORE_ASSERTIONS_SQL}"
grep -Eq '^AGE-SECRET-KEY-1[023456789ACDEFGHJKLMNPQRSTUVWXYZ]+$' "${RESTORE_AGE_IDENTITY_FILE}" || \
    fail_restore "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
require_command docker
verify_recovery_tool_versions
runtime_age_sha256="$(sha256_file "$(resolved_command_path age)")"
runtime_jq_sha256="$(sha256_file "$(resolved_command_path jq)")"
ensure_private_directory "${RESTORE_REPORT_ROOT}"
ensure_private_directory "${RESTORE_STAGING_ROOT}"
acquire_recovery_lock "${RESTORE_LOCK_PATH}" "${RESTORE_LOCK_WAIT_SECONDS}"
cleanup_abandoned_plaintext "${RESTORE_STAGING_ROOT}" restore
cleanup_legacy_plaintext "${RESTORE_REPORT_ROOT}" restore

current_stage="${DUIT_STAGE_ARTIFACT_VERIFICATION}"
failure_category=integrity
verify_artifact_set "${generation_directory}" "${marker_path}" "${RESTORE_SIGNING_PUBLIC_KEY}"
restore_operation_id="restore-$(date -u +'%Y%m%dT%H%M%SZ')-$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')"
restore_report="${RESTORE_REPORT_ROOT}/${VERIFIED_BACKUP_ID}.restore.json"

current_stage="${DUIT_STAGE_TARGET_VALIDATION}"
failure_category=safety
docker inspect --type container "${RESTORE_TARGET_CONTAINER}" >/dev/null 2>&1 || \
    fail_restore "${current_stage}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
[[ "$(docker inspect --format '{{.State.Running}}' "${RESTORE_TARGET_CONTAINER}")" == true ]] || \
    fail_restore "${current_stage}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
target_container_id="$(docker inspect --format '{{.Id}}' "${RESTORE_TARGET_CONTAINER}")"
[[ "${target_container_id}" =~ ^[0-9a-f]{64}$ ]] || \
    fail_restore "${current_stage}" safety "${DUIT_EXIT_SAFETY}"
runtime_pg_restore_sha256="$(docker exec "${RESTORE_TARGET_CONTAINER}" sh -c 'sha256sum "$(command -v pg_restore)"' | awk '{print $1}')"
[[ "${runtime_pg_restore_sha256}" =~ ^[0-9a-f]{64}$ ]] || \
    fail_restore "${current_stage}" authenticity "${DUIT_EXIT_AUTHENTICITY}"
[[ "${runtime_pg_restore_sha256}" == "$(jq -r '.source.pg_restore_binary_sha256' "${VERIFIED_MANIFEST_PATH}")" ]] || \
    fail_restore "${current_stage}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
actual_socket="$(postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" postgres "SHOW unix_socket_directories;")" || \
    fail_restore "${current_stage}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
actual_port="$(postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" postgres "SHOW port;")" || \
    fail_restore "${current_stage}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
actual_fingerprint="$(postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" postgres \
    "SELECT system_identifier::text FROM pg_control_system();")" || \
    fail_restore "${current_stage}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
[[ ",${actual_socket// /}," == *",${RESTORE_TARGET_SOCKET},"* ]] || \
    fail_restore "${current_stage}" safety "${DUIT_EXIT_SAFETY}"
[[ "${actual_port}" == "${RESTORE_TARGET_PORT}" ]] || \
    fail_restore "${current_stage}" safety "${DUIT_EXIT_SAFETY}"
[[ "${actual_fingerprint}" == "${RESTORE_EXPECTED_CLUSTER_FINGERPRINT}" ]] || \
    fail_restore "${current_stage}" safety "${DUIT_EXIT_SAFETY}"

if [[ "${RESTORE_TARGET_MODE}" == explicit-empty ]]; then
    expected_confirmation="EMPTY-${RESTORE_TARGET_DATABASE}-${RESTORE_EXPECTED_CLUSTER_FINGERPRINT}"
    [[ "${RESTORE_DESTRUCTIVE_CONFIRMATION}" == "${expected_confirmation}" ]] || \
        fail_restore "${current_stage}" safety "${DUIT_EXIT_SAFETY}"
elif [[ "${RESTORE_TARGET_ENVIRONMENT}" == production ]]; then
    expected_confirmation="RESTORE-${RESTORE_TARGET_DATABASE}-${RESTORE_EXPECTED_CLUSTER_FINGERPRINT}"
    [[ "${RESTORE_DESTRUCTIVE_CONFIRMATION}" == "${expected_confirmation}" ]] || \
        fail_restore "${current_stage}" safety "${DUIT_EXIT_SAFETY}"
elif [[ "${RESTORE_DESTRUCTIVE_CONFIRMATION}" != "RESTORE-${RESTORE_TARGET_DATABASE}" ]]; then
    fail_restore "${current_stage}" safety "${DUIT_EXIT_SAFETY}"
fi

database_exists="$(postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" postgres \
    "SELECT EXISTS(SELECT 1 FROM pg_database WHERE datname = '${RESTORE_TARGET_DATABASE}');")" || \
    fail_restore "${current_stage}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
if [[ "${RESTORE_TARGET_MODE}" == create ]]; then
    [[ "${database_exists}" == f ]] || fail_restore "${current_stage}" safety "${DUIT_EXIT_SAFETY}"
else
    [[ "${database_exists}" == t ]] || fail_restore "${current_stage}" safety "${DUIT_EXIT_SAFETY}"
    user_object_count="$(postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" "${RESTORE_TARGET_DATABASE}" \
        "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname NOT IN ('pg_catalog','information_schema') AND n.nspname !~ '^pg_toast' AND c.relkind IN ('r','p','v','m','S','f');")" || \
        fail_restore "${current_stage}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
    [[ "${user_object_count}" == 0 ]] || fail_restore "${current_stage}" safety "${DUIT_EXIT_SAFETY}"
fi

target_server_version_num="$(postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" postgres "SHOW server_version_num;")"
source_server_version_num="$(jq -r '.source.postgres_server_version_num' "${VERIFIED_MANIFEST_PATH}")"
[[ "${target_server_version_num:0:2}" == "${source_server_version_num:0:2}" ]] || \
    fail_restore "${current_stage}" compatibility "${DUIT_EXIT_COMPATIBILITY}"

for extension in pgcrypto timescaledb vector; do
    version="$(jq -r --arg extension "${extension}" '.database.required_extensions[$extension]' "${VERIFIED_MANIFEST_PATH}")"
    [[ "${version}" =~ ^[0-9]+([.][0-9]+)*$ ]] || \
        fail_restore "${current_stage}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
    available="$(postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" postgres \
        "SELECT EXISTS(SELECT 1 FROM pg_available_extension_versions WHERE name='${extension}' AND version='${version}');")" || \
        fail_restore "${current_stage}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
    [[ "${available}" == t ]] || fail_restore "${current_stage}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
done

plaintext_size="$(jq -r '.archive.plaintext_size_bytes' "${VERIFIED_MANIFEST_PATH}")"
source_database_size="$(jq -r '.source.database_size_bytes' "${VERIFIED_MANIFEST_PATH}")"
require_uint plaintext_size "${plaintext_size}"
require_uint source_database_size "${source_database_size}"
decrypt_upper_bound="$(ceil_percent "${plaintext_size}" "${RESTORE_DECRYPT_BOUND_PERCENT}")"
restore_from_database="$(ceil_percent "${source_database_size}" "${RESTORE_DATABASE_EXPANSION_PERCENT}")"
restore_from_archive="$(ceil_percent "${plaintext_size}" "${RESTORE_ARCHIVE_EXPANSION_PERCENT}")"
if ((restore_from_database > restore_from_archive)); then
    restored_database_upper_bound="${restore_from_database}"
else
    restored_database_upper_bound="${restore_from_archive}"
fi
decrypt_required_free="$((decrypt_upper_bound + RESTORE_SAFETY_RESERVE_BYTES))"
target_required_free="$((restored_database_upper_bound + RESTORE_SAFETY_RESERVE_BYTES))"
require_capacity "${RESTORE_STAGING_ROOT}" "${decrypt_required_free}"
target_data_directory="$(postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" postgres "SHOW data_directory;")"
target_free_kib="$(docker exec "${RESTORE_TARGET_CONTAINER}" df -Pk "${target_data_directory}" | awk 'NR == 2 {print $4}')"
require_uint target_free_kib "${target_free_kib}"
((target_free_kib * 1024 >= target_required_free)) || \
    fail_restore "${DUIT_STAGE_PREFLIGHT}" capacity "${DUIT_EXIT_CAPACITY}"

current_stage="${DUIT_STAGE_DECRYPTION}"
failure_category=integrity
decrypted_archive="${RESTORE_STAGING_ROOT}/duit-restore-plaintext-${VERIFIED_BACKUP_ID}-${restore_operation_id}.dump.partial"
age --decrypt --identity "${RESTORE_AGE_IDENTITY_FILE}" \
    --output "${decrypted_archive}" "${VERIFIED_ARCHIVE_PATH}" || \
    fail_restore "${current_stage}" integrity "${DUIT_EXIT_INTEGRITY}"
chmod 0600 -- "${decrypted_archive}"
[[ "$(sha256_file "${decrypted_archive}")" == "$(jq -r '.archive.plaintext_sha256' "${VERIFIED_MANIFEST_PATH}")" ]] || \
    fail_restore "${current_stage}" integrity "${DUIT_EXIT_INTEGRITY}"
archive_toc="${RESTORE_STAGING_ROOT}/.${VERIFIED_BACKUP_ID}.toc.$$"
filtered_toc="${RESTORE_STAGING_ROOT}/.${VERIFIED_BACKUP_ID}.filtered-toc.$$"
docker exec -i "${RESTORE_TARGET_CONTAINER}" pg_restore --list < "${decrypted_archive}" > "${archive_toc}" || \
    fail_restore "${DUIT_STAGE_ARCHIVE_INSPECTION}" integrity "${DUIT_EXIT_INTEGRITY}"
deferred_transaction_constraints=(
    fk_anomaly_transaction_scores_transaction_owner
    fk_anomaly_alerts_transaction_owner
    fk_receipt_extractions_transaction_owner
    fk_statement_rows_transaction_owner
    fk_email_extractions_transaction_owner
)
for constraint_name in "${deferred_transaction_constraints[@]}"; do
    [[ "$(grep -c "${constraint_name}" "${archive_toc}")" == 1 ]] || \
        fail_restore "${DUIT_STAGE_ARCHIVE_INSPECTION}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
done
awk '
  /fk_anomaly_transaction_scores_transaction_owner|fk_anomaly_alerts_transaction_owner|fk_receipt_extractions_transaction_owner|fk_statement_rows_transaction_owner|fk_email_extractions_transaction_owner/ {
    print "; deferred-by-duit-restore " $0
    next
  }
  { print }
' "${archive_toc}" > "${filtered_toc}"
chmod 0600 "${archive_toc}" "${filtered_toc}"

if [[ "${RESTORE_TARGET_MODE}" == create ]]; then
    docker exec "${RESTORE_TARGET_CONTAINER}" createdb \
        --username="${RESTORE_TARGET_USER}" --no-password "${RESTORE_TARGET_DATABASE}" || \
        fail_restore "${DUIT_STAGE_RESTORE}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
    target_created_by_operation=1
    postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" postgres \
        "COMMENT ON DATABASE \"${RESTORE_TARGET_DATABASE}\" IS 'duit_restore_operation=${restore_operation_id}';" >/dev/null || \
        fail_restore "${DUIT_STAGE_RESTORE}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
    database_comment="$(postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" postgres \
        "SELECT shobj_description(oid, 'pg_database') FROM pg_database WHERE datname='${RESTORE_TARGET_DATABASE}';")"
    [[ "${database_comment}" == "duit_restore_operation=${restore_operation_id}" ]] || \
        fail_restore "${DUIT_STAGE_RESTORE}" safety "${DUIT_EXIT_SAFETY}"
fi

for extension in pgcrypto vector timescaledb; do
    version="$(jq -r --arg extension "${extension}" '.database.required_extensions[$extension]' "${VERIFIED_MANIFEST_PATH}")"
    postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" "${RESTORE_TARGET_DATABASE}" \
        "CREATE EXTENSION IF NOT EXISTS \"${extension}\" VERSION '${version}';" >/dev/null || \
        fail_restore "${DUIT_STAGE_RESTORE}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
done
postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" "${RESTORE_TARGET_DATABASE}" \
    "SELECT timescaledb_pre_restore();" >/dev/null || \
    fail_restore "${DUIT_STAGE_RESTORE}" restore "${DUIT_EXIT_RESTORE}"

current_stage="${DUIT_STAGE_RESTORE}"
failure_category=restore
for restore_section in pre-data data; do
    docker exec -i "${RESTORE_TARGET_CONTAINER}" pg_restore \
        --username="${RESTORE_TARGET_USER}" \
        --dbname="${RESTORE_TARGET_DATABASE}" \
        --no-password \
        --no-owner \
        --no-privileges \
        --exit-on-error \
        --section="${restore_section}" < "${decrypted_archive}" || \
        fail_restore "${current_stage}" restore "${DUIT_EXIT_RESTORE}"
done
container_restore_list="/tmp/duit-${restore_operation_id}.list"
docker cp "${filtered_toc}" "${RESTORE_TARGET_CONTAINER}:${container_restore_list}" >/dev/null || \
    fail_restore "${current_stage}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
docker exec --user root "${RESTORE_TARGET_CONTAINER}" chmod 0444 "${container_restore_list}" >/dev/null || \
    fail_restore "${current_stage}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
docker exec -i "${RESTORE_TARGET_CONTAINER}" pg_restore \
    --username="${RESTORE_TARGET_USER}" \
    --dbname="${RESTORE_TARGET_DATABASE}" \
    --no-password \
    --no-owner \
    --no-privileges \
    --exit-on-error \
    --section=post-data \
    --use-list="${container_restore_list}" < "${decrypted_archive}" || \
    fail_restore "${current_stage}" restore "${DUIT_EXIT_RESTORE}"
docker exec --user root "${RESTORE_TARGET_CONTAINER}" rm -f -- "${container_restore_list}" >/dev/null || \
    fail_restore "${current_stage}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
container_restore_list=
postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" "${RESTORE_TARGET_DATABASE}" \
    "SELECT timescaledb_post_restore();" >/dev/null || \
    fail_restore "${current_stage}" restore "${DUIT_EXIT_RESTORE}"
postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" "${RESTORE_TARGET_DATABASE}" \
    "ALTER TABLE ONLY public.anomaly_transaction_scores
       ADD CONSTRAINT fk_anomaly_transaction_scores_transaction_owner
       FOREIGN KEY (transaction_id, transaction_occurred_at, user_id)
       REFERENCES public.transactions(id, occurred_at, user_id)
       ON UPDATE CASCADE ON DELETE CASCADE;
     ALTER TABLE ONLY public.anomaly_alerts
       ADD CONSTRAINT fk_anomaly_alerts_transaction_owner
       FOREIGN KEY (transaction_id, transaction_occurred_at, user_id)
       REFERENCES public.transactions(id, occurred_at, user_id)
       ON UPDATE CASCADE ON DELETE CASCADE;
     ALTER TABLE ONLY public.receipt_extractions
       ADD CONSTRAINT fk_receipt_extractions_transaction_owner
       FOREIGN KEY (transaction_id, transaction_occurred_at, user_id)
       REFERENCES public.transactions(id, occurred_at, user_id)
       ON UPDATE CASCADE ON DELETE SET NULL (transaction_id, transaction_occurred_at);
     ALTER TABLE ONLY public.statement_rows
       ADD CONSTRAINT fk_statement_rows_transaction_owner
       FOREIGN KEY (transaction_id, transaction_occurred_at, user_id)
       REFERENCES public.transactions(id, occurred_at, user_id)
       ON UPDATE CASCADE ON DELETE SET NULL (transaction_id, transaction_occurred_at);
     ALTER TABLE ONLY public.email_extractions
       ADD CONSTRAINT fk_email_extractions_transaction_owner
       FOREIGN KEY (transaction_id, transaction_occurred_at, user_id)
       REFERENCES public.transactions(id, occurred_at, user_id)
       ON UPDATE CASCADE ON DELETE SET NULL (transaction_id, transaction_occurred_at);" >/dev/null || \
    fail_restore "${current_stage}" restore "${DUIT_EXIT_RESTORE}"

current_stage="${DUIT_STAGE_FLYWAY_VALIDATION}"
failure_category=validation
restored_extensions="$(postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" "${RESTORE_TARGET_DATABASE}" \
    "SELECT jsonb_object_agg(extname, extversion ORDER BY extname)::text FROM pg_extension WHERE extname IN ('pgcrypto','timescaledb','vector');")"
[[ "$(jq --compact-output --sort-keys . <<<"${restored_extensions}")" == \
   "$(jq --compact-output --sort-keys '.database.required_extensions' "${VERIFIED_MANIFEST_PATH}")" ]] || \
    fail_restore "${current_stage}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
manifest_flyway_history="$(jq -r '[.database.flyway_history[] | (.version + ":" + (.checksum | tostring))] | join(",")' "${VERIFIED_MANIFEST_PATH}")"
container_flyway_history="$(postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" "${RESTORE_TARGET_DATABASE}" \
    "SELECT string_agg(version || ':' || COALESCE(checksum::text, 'null'), ',' ORDER BY installed_rank) FROM flyway_schema_history WHERE success;")" || \
    fail_restore "${current_stage}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
[[ "${container_flyway_history}" == "${manifest_flyway_history}" ]] || \
    fail_restore "${current_stage}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
[[ -n "${RESTORE_JDBC_URL}" && -n "${RESTORE_DATABASE_PASSWORD}" ]] || \
    fail_restore "${current_stage}" configuration "${DUIT_EXIT_CONFIGURATION}"
export RECOVERY_JDBC_URL="${RESTORE_JDBC_URL}"
export RECOVERY_JDBC_USER="${RESTORE_TARGET_USER}"
export RECOVERY_JDBC_PASSWORD="${RESTORE_DATABASE_PASSWORD}"
export RECOVERY_EXPECTED_DATABASE="${RESTORE_TARGET_DATABASE}"
export RECOVERY_EXPECTED_CLUSTER_FINGERPRINT="${RESTORE_EXPECTED_CLUSTER_FINGERPRINT}"
export RECOVERY_EXPECTED_SERVER_MAJOR="$((target_server_version_num / 10000))"
export RECOVERY_EXPECTED_FLYWAY_HISTORY="${manifest_flyway_history}"
"${PROJECT_DIR}/gradlew" --no-daemon --quiet recoveryFlywayValidate || \
    fail_restore "${current_stage}" validation "${DUIT_EXIT_VALIDATION}"

current_stage="${DUIT_STAGE_INTEGRITY_ASSERTIONS}"
invalid_constraints="$(postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" "${RESTORE_TARGET_DATABASE}" \
    "SELECT count(*) FROM pg_constraint WHERE NOT convalidated;")"
[[ "${invalid_constraints}" == 0 ]] || fail_restore "${current_stage}" validation "${DUIT_EXIT_VALIDATION}"
deferred_constraint_count="$(postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" "${RESTORE_TARGET_DATABASE}" \
    "SELECT count(*) FROM pg_constraint
     WHERE conname IN (
       'fk_anomaly_transaction_scores_transaction_owner',
       'fk_anomaly_alerts_transaction_owner',
       'fk_receipt_extractions_transaction_owner',
       'fk_statement_rows_transaction_owner',
       'fk_email_extractions_transaction_owner'
     ) AND convalidated;")"
[[ "${deferred_constraint_count}" == 5 ]] || fail_restore "${current_stage}" validation "${DUIT_EXIT_VALIDATION}"
hypertable_count="$(postgres_exec "${RESTORE_TARGET_CONTAINER}" "${RESTORE_TARGET_USER}" "${RESTORE_TARGET_DATABASE}" \
    "SELECT count(*) FROM timescaledb_information.hypertables WHERE hypertable_name='transactions';")"
[[ "${hypertable_count}" == 1 ]] || fail_restore "${current_stage}" validation "${DUIT_EXIT_VALIDATION}"
if [[ -n "${RESTORE_ASSERTIONS_SQL}" ]]; then
    docker exec -i "${RESTORE_TARGET_CONTAINER}" psql \
        --username="${RESTORE_TARGET_USER}" --dbname="${RESTORE_TARGET_DATABASE}" \
        --no-password --set=ON_ERROR_STOP=1 < "${RESTORE_ASSERTIONS_SQL}" >/dev/null || \
        fail_restore "${current_stage}" validation "${DUIT_EXIT_VALIDATION}"
fi

database_recovery_passed=1
current_stage="${DUIT_STAGE_PRIVACY_RECONCILIATION}"
if [[ "${RESTORE_TARGET_ENVIRONMENT}" =~ ^(production|staging)$ ]]; then
    write_restore_report database_recovery_passed none false blocked "${DUIT_EXIT_PRIVACY_BLOCKED}"
    recovery_event "${current_stage}" blocked privacy "${DUIT_EXIT_PRIVACY_BLOCKED}" >&2
    exit "${DUIT_EXIT_PRIVACY_BLOCKED}"
fi

current_stage="${DUIT_STAGE_APPLICATION_SMOKE}"
failure_category=validation
export RESTORED_DATABASE_CONTAINER="${RESTORE_TARGET_CONTAINER}"
export RESTORED_DATABASE_NAME="${RESTORE_TARGET_DATABASE}"
"${RESTORE_SMOKE_COMMAND}" || fail_restore "${current_stage}" validation "${DUIT_EXIT_VALIDATION}"

current_stage="${DUIT_STAGE_COMPLETE}"
write_restore_report passed none false synthetic_not_applicable 0
recovery_event "${DUIT_STAGE_COMPLETE}" passed none 0
