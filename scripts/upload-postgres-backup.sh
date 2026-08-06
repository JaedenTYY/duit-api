#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(CDPATH='' cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(CDPATH='' cd -- "${SCRIPT_DIR}/.." && pwd)"
# shellcheck source=lib/backup-common.sh
source "${SCRIPT_DIR}/lib/backup-common.sh"
# shellcheck source=lib/azure-upload-common.sh
source "${SCRIPT_DIR}/lib/azure-upload-common.sh"
load_recovery_tool_lock "${SCRIPT_DIR}"

BACKUP_ROOT="${BACKUP_ROOT:-${PROJECT_DIR}/backups/postgres}"
BACKUP_LOCK_PATH="${BACKUP_LOCK_PATH:-${BACKUP_ROOT}/.recovery-operation.lock}"
BACKUP_LOCK_WAIT_SECONDS="${BACKUP_LOCK_WAIT_SECONDS:-30}"
BACKUP_SIGNING_PUBLIC_KEY="${BACKUP_SIGNING_PUBLIC_KEY:-}"
AZURE_BACKUP_CONTAINER_URL="${AZURE_BACKUP_CONTAINER_URL:-}"
AZURE_BACKUP_PREFIX="${AZURE_BACKUP_PREFIX:-duit-postgres}"
AZURE_UPLOAD_RETRY_COUNT="${AZURE_UPLOAD_RETRY_COUNT:-3}"
AZURE_READ_BACK_RESERVE_BYTES="${AZURE_READ_BACK_RESERVE_BYTES:-1073741824}"
AZURE_UPLOAD_REPORT_ROOT="${AZURE_UPLOAD_REPORT_ROOT:-${PROJECT_DIR}/build/reports/recovery/uploads}"
BACKUP_METRICS_FILE="${BACKUP_METRICS_FILE:-${BACKUP_ROOT}/metrics/duit-recovery.prom}"

if [[ "${1:-}" == --latest ]]; then
    require_regular_file "${BACKUP_ROOT}/last-successful-backup-id"
    latest_backup_id="$(tr -d '\n' < "${BACKUP_ROOT}/last-successful-backup-id")"
    assert_backup_id "${latest_backup_id}"
    generation_directory="${BACKUP_ROOT}/${latest_backup_id}"
    marker_path="${generation_directory}/${latest_backup_id}.complete.json"
else
    generation_directory="${1:-}"
    marker_path="${2:-}"
fi

work_root=
started_epoch="$(date -u +%s)"

cleanup() {
    local exit_code=$?
    if [[ -n "${work_root}" && -d "${work_root}" && ! -L "${work_root}" ]]; then
        rm -rf -- "${work_root:?}"
    fi
    release_recovery_lock
    exit "${exit_code}"
}
trap cleanup EXIT

[[ -n "${generation_directory}" && -n "${marker_path}" ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" usage "${DUIT_EXIT_USAGE}"
require_uint AZURE_UPLOAD_RETRY_COUNT "${AZURE_UPLOAD_RETRY_COUNT}"
require_uint AZURE_READ_BACK_RESERVE_BYTES "${AZURE_READ_BACK_RESERVE_BYTES}"
((AZURE_UPLOAD_RETRY_COUNT >= 1 && AZURE_UPLOAD_RETRY_COUNT <= 5)) || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
[[ "${AZURE_BACKUP_CONTAINER_URL}" =~ ^https://[a-z0-9]{3,24}\.blob\.core\.windows\.net/[a-z0-9][a-z0-9-]{1,61}[a-z0-9]$ ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
[[ "${AZURE_BACKUP_CONTAINER_URL}" != *\?* && "${AZURE_BACKUP_CONTAINER_URL}" != *\#* ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
[[ "${AZURE_BACKUP_PREFIX}" =~ ^[a-z0-9][a-z0-9/_-]{0,127}$ && "${AZURE_BACKUP_PREFIX}" != *..* ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
require_regular_file "${BACKUP_SIGNING_PUBLIC_KEY}"
verify_recovery_tool_versions
AZCOPY_EXECUTABLE="$(resolved_command_path azcopy)"
ensure_private_directory "${AZURE_UPLOAD_REPORT_ROOT}"
acquire_recovery_lock "${BACKUP_LOCK_PATH}" "${BACKUP_LOCK_WAIT_SECONDS}"
verify_artifact_set "${generation_directory}" "${marker_path}" "${BACKUP_SIGNING_PUBLIC_KEY}"

marker_prefix="$(jq -r '.objects[0].name | split("/")[:-1] | join("/")' "${marker_path}")"
[[ "${marker_prefix}" == "${AZURE_BACKUP_PREFIX}/${VERIFIED_BACKUP_ID}" ]] || \
    recovery_fail "${DUIT_STAGE_COMPLETION_MARKER}" safety "${DUIT_EXIT_SAFETY}"

largest_object=0
for path in "${VERIFIED_MANIFEST_PATH}" "${VERIFIED_SIGNATURE_PATH}" "${VERIFIED_ARCHIVE_PATH}" "${VERIFIED_REPORT_PATH}"; do
    size="$(file_size_bytes "${path}")"
    ((size > largest_object)) && largest_object="${size}"
done
read_back_required_free="$((largest_object + AZURE_READ_BACK_RESERVE_BYTES))"
require_capacity "${AZURE_UPLOAD_REPORT_ROOT}" "${read_back_required_free}"

work_root="$(mktemp -d "${AZURE_UPLOAD_REPORT_ROOT}/.upload-${VERIFIED_BACKUP_ID}.XXXXXX")"
chmod 0700 "${work_root}"
export AZCOPY_AUTO_LOGIN_TYPE=MSI
export AZCOPY_LOG_LOCATION="${work_root}/logs"
export AZCOPY_JOB_PLAN_LOCATION="${work_root}/plans"
mkdir -m 0700 "${AZCOPY_LOG_LOCATION}" "${AZCOPY_JOB_PLAN_LOCATION}"

for role in signed_manifest manifest_signature encrypted_archive verification_report; do
    name="$(jq -r --arg role "${role}" '.objects[] | select(.role == $role) | .name' "${marker_path}")"
    expected_sha="$(jq -r --arg role "${role}" '.objects[] | select(.role == $role) | .sha256' "${marker_path}")"
    local_path="${generation_directory}/$(basename -- "${name}")"
    read_back_path="${work_root}/$(basename -- "${name}")"
    ensure_remote_object "${local_path}" "${name}" "${expected_sha}" "${read_back_path}"
done

# The marker is deliberately uploaded only after every authoritative object has
# been uploaded and independently read back. It remains an untrusted index.
marker_object_name="${AZURE_BACKUP_PREFIX}/${VERIFIED_BACKUP_ID}/${VERIFIED_BACKUP_ID}.complete.json"
read_back_marker="${work_root}/marker.read-back.json"
ensure_remote_object "${marker_path}" "${marker_object_name}" \
    "$(sha256_file "${marker_path}")" "${read_back_marker}"

completed_epoch="$(date -u +%s)"
duration_seconds="$((completed_epoch - started_epoch))"
raw_report="${work_root}/upload-report.raw.json"
report_path="${AZURE_UPLOAD_REPORT_ROOT}/${VERIFIED_BACKUP_ID}.upload.json"
jq --null-input \
    --arg backup_id "${VERIFIED_BACKUP_ID}" \
    --arg completed_at "$(date -u +'%Y-%m-%dT%H:%M:%SZ')" \
    --arg auth_mode managed_identity \
    --arg azcopy_version "${AZCOPY_VERSION}" \
    --arg azcopy_binary_sha256 "$(sha256_file "${AZCOPY_EXECUTABLE}")" \
    --argjson duration "${duration_seconds}" \
    --argjson read_back_required "${read_back_required_free}" \
    --argjson objects_created "${AZURE_OBJECTS_CREATED}" \
    --argjson objects_reused "${AZURE_OBJECTS_REUSED}" \
    --argjson ambiguous_recovered "${AZURE_AMBIGUOUS_WRITES_RECOVERED}" \
    '{
      schema_version: 1,
      backup_id: $backup_id,
      status: "passed",
      authentication: $auth_mode,
      tool: {name: "azcopy", version: $azcopy_version, binary_sha256: $azcopy_binary_sha256},
      objects_created: $objects_created,
      objects_reused: $objects_reused,
      ambiguous_writes_recovered_by_read_back: $ambiguous_recovered,
      read_back_verifications: 5,
      completion_marker_uploaded_last: true,
      elapsed_seconds: $duration,
      read_back_required_free_bytes: $read_back_required,
      completed_at_utc: $completed_at,
      failure_category: "none"
    }' > "${raw_report}"
canonicalize_json "${raw_report}" "${report_path}"

metric_tmp="${work_root}/upload.prom"
{
    printf 'duit_backup_upload_success 1\n'
    printf 'duit_backup_upload_last_success_timestamp_seconds %s\n' "${completed_epoch}"
    printf 'duit_backup_upload_duration_seconds %s\n' "${duration_seconds}"
} > "${metric_tmp}"
merge_prometheus_metric_file "${BACKUP_METRICS_FILE}" "${metric_tmp}"

recovery_event "${DUIT_STAGE_COMPLETE}" passed none 0
