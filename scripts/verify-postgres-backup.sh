#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(CDPATH='' cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib/backup-common.sh
source "${SCRIPT_DIR}/lib/backup-common.sh"
load_recovery_tool_lock "${SCRIPT_DIR}"

generation_directory="${1:-}"
marker_path="${2:-}"
signing_public_key="${BACKUP_SIGNING_PUBLIC_KEY:-}"
backup_root="${BACKUP_ROOT:-$(dirname -- "${generation_directory:-.}")}"
lock_path="${BACKUP_LOCK_PATH:-${backup_root}/.recovery-operation.lock}"
lock_wait_seconds="${BACKUP_LOCK_WAIT_SECONDS:-30}"

cleanup() {
    local exit_code=$?
    if [[ "${exit_code}" -eq "${DUIT_EXIT_INTEGRITY}" || "${exit_code}" -eq "${DUIT_EXIT_AUTHENTICITY}" ]]; then
        local metric_root metric_tmp
        metric_root="${BACKUP_METRICS_FILE:-${backup_root}/metrics/duit-recovery.prom}"
        metric_tmp="${backup_root}/.corruption-metric.$$"
        printf 'duit_backup_corruption_detected 1\n' > "${metric_tmp}"
        merge_prometheus_metric_file "${metric_root}" "${metric_tmp}" || true
        rm -f -- "${metric_tmp}"
    fi
    release_recovery_lock
    exit "${exit_code}"
}
trap cleanup EXIT

[[ -n "${generation_directory}" && -n "${marker_path}" ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" usage "${DUIT_EXIT_USAGE}"
require_regular_file "${signing_public_key}"
require_command jq
require_command openssl
acquire_recovery_lock "${lock_path}" "${lock_wait_seconds}"
verify_artifact_set "${generation_directory}" "${marker_path}" "${signing_public_key}"
recovery_event "${DUIT_STAGE_ARTIFACT_VERIFICATION}" passed none 0
