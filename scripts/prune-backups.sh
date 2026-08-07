#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(CDPATH='' cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(CDPATH='' cd -- "${SCRIPT_DIR}/.." && pwd)"
# shellcheck source=lib/backup-common.sh
source "${SCRIPT_DIR}/lib/backup-common.sh"
load_recovery_tool_lock "${SCRIPT_DIR}"

BACKUP_ROOT="${BACKUP_ROOT:-${PROJECT_DIR}/backups/postgres}"
BACKUP_LOCK_PATH="${BACKUP_LOCK_PATH:-${BACKUP_ROOT}/.recovery-operation.lock}"
BACKUP_LOCK_WAIT_SECONDS="${BACKUP_LOCK_WAIT_SECONDS:-30}"
BACKUP_SIGNING_PUBLIC_KEY="${BACKUP_SIGNING_PUBLIC_KEY:-}"
BACKUP_RETENTION_DAILY="${BACKUP_RETENTION_DAILY:-7}"
BACKUP_RETENTION_WEEKLY="${BACKUP_RETENTION_WEEKLY:-4}"
BACKUP_RETENTION_MONTHLY="${BACKUP_RETENTION_MONTHLY:-3}"
BACKUP_RETENTION_MINIMUM_VERIFIED="${BACKUP_RETENTION_MINIMUM_VERIFIED:-3}"
BACKUP_RETENTION_REPORT_ROOT="${BACKUP_RETENTION_REPORT_ROOT:-${PROJECT_DIR}/build/reports/recovery/retention}"
BACKUP_METRICS_FILE="${BACKUP_METRICS_FILE:-${BACKUP_ROOT}/metrics/duit-recovery.prom}"

cleanup() {
    local exit_code=$?
    release_recovery_lock
    exit "${exit_code}"
}
trap cleanup EXIT

for variable in BACKUP_RETENTION_DAILY BACKUP_RETENTION_WEEKLY BACKUP_RETENTION_MONTHLY BACKUP_RETENTION_MINIMUM_VERIFIED; do
    require_uint "${variable}" "${!variable}"
done
((BACKUP_RETENTION_MINIMUM_VERIFIED >= 1)) || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
require_regular_file "${BACKUP_SIGNING_PUBLIC_KEY}"
require_command jq
ensure_private_directory "${BACKUP_ROOT}"
ensure_private_directory "${BACKUP_RETENTION_REPORT_ROOT}"
acquire_recovery_lock "${BACKUP_LOCK_PATH}" "${BACKUP_LOCK_WAIT_SECONDS}"

mapfile -t generations < <(find -P "${BACKUP_ROOT}" -mindepth 1 -maxdepth 1 -type d \
    -name 'duit-pg-????????T??????Z-????????????????' -print | LC_ALL=C sort -r)
verified=()
for generation in "${generations[@]}"; do
    [[ ! -L "${generation}" ]] || recovery_fail "${DUIT_STAGE_RETENTION}" safety "${DUIT_EXIT_SAFETY}"
    backup_id="$(basename -- "${generation}")"
    assert_backup_id "${backup_id}"
    marker="${generation}/${backup_id}.complete.json"
    verify_artifact_set "${generation}" "${marker}" "${BACKUP_SIGNING_PUBLIC_KEY}"
    regular_file_count="$(find -P "${generation}" -mindepth 1 -maxdepth 1 -type f | wc -l | tr -d ' ')"
    other_entry_count="$(find -P "${generation}" -mindepth 1 -maxdepth 1 ! -type f | wc -l | tr -d ' ')"
    [[ "${regular_file_count}" == 5 && "${other_entry_count}" == 0 ]] || \
        recovery_fail "${DUIT_STAGE_RETENTION}" safety "${DUIT_EXIT_SAFETY}"
    verified+=("${generation}")
done

declare -A keep=()
declare -A daily_seen=()
declare -A weekly_seen=()
declare -A monthly_seen=()
daily_count=0
weekly_count=0
monthly_count=0

for index in "${!verified[@]}"; do
    generation="${verified[$index]}"
    backup_id="$(basename -- "${generation}")"
    compact_timestamp="${backup_id#duit-pg-}"
    compact_timestamp="${compact_timestamp%%-*}"
    day="${compact_timestamp:0:8}"
    month="${compact_timestamp:0:6}"
    iso_date="${day:0:4}-${day:4:2}-${day:6:2}"
    week="$(date -u -d "${iso_date}" +%G-W%V)"

    if ((index < BACKUP_RETENTION_MINIMUM_VERIFIED)); then
        keep["${generation}"]=minimum
    fi
    if [[ -z "${daily_seen[${day}]:-}" && "${daily_count}" -lt "${BACKUP_RETENTION_DAILY}" ]]; then
        daily_seen["${day}"]=1
        keep["${generation}"]=daily
        daily_count=$((daily_count + 1))
    fi
    if [[ -z "${weekly_seen[${week}]:-}" && "${weekly_count}" -lt "${BACKUP_RETENTION_WEEKLY}" ]]; then
        weekly_seen["${week}"]=1
        keep["${generation}"]=weekly
        weekly_count=$((weekly_count + 1))
    fi
    if [[ -z "${monthly_seen[${month}]:-}" && "${monthly_count}" -lt "${BACKUP_RETENTION_MONTHLY}" ]]; then
        monthly_seen["${month}"]=1
        keep["${generation}"]=monthly
        monthly_count=$((monthly_count + 1))
    fi
done

deleted=0
for generation in "${verified[@]}"; do
    [[ -n "${keep[${generation}]:-}" ]] && continue
    backup_id="$(basename -- "${generation}")"
    for suffix in dump.age manifest.json manifest.ed25519 verification.json complete.json; do
        path="${generation}/${backup_id}.${suffix}"
        require_regular_file "${path}"
        rm -- "${path}"
    done
    rmdir -- "${generation}"
    deleted=$((deleted + 1))
done

report_path="${BACKUP_RETENTION_REPORT_ROOT}/retention-$(date -u +'%Y%m%dT%H%M%SZ').json"
raw_report="${report_path}.raw.$$"
jq --null-input \
    --arg completed_at "$(date -u +'%Y-%m-%dT%H:%M:%SZ')" \
    --argjson verified_count "${#verified[@]}" \
    --argjson deleted_count "${deleted}" \
    --argjson minimum "${BACKUP_RETENTION_MINIMUM_VERIFIED}" \
    --argjson daily "${BACKUP_RETENTION_DAILY}" \
    --argjson weekly "${BACKUP_RETENTION_WEEKLY}" \
    --argjson monthly "${BACKUP_RETENTION_MONTHLY}" \
    '{
      schema_version: 1,
      status: "passed",
      completed_at_utc: $completed_at,
      verified_generation_count: $verified_count,
      deletion_count: $deleted_count,
      policy: {minimum_verified: $minimum, daily: $daily, weekly: $weekly, monthly: $monthly},
      symlinks_followed: false,
      active_partial_generations_deleted: false,
      failure_category: "none"
    }' > "${raw_report}"
canonicalize_json "${raw_report}" "${report_path}"
rm -f -- "${raw_report}"

metric_tmp="${BACKUP_RETENTION_REPORT_ROOT}/retention.prom.$$"
printf 'duit_backup_retention_deletion_count %s\n' "${deleted}" > "${metric_tmp}"
merge_prometheus_metric_file "${BACKUP_METRICS_FILE}" "${metric_tmp}"
rm -f -- "${metric_tmp}"
recovery_event "${DUIT_STAGE_COMPLETE}" passed none 0
