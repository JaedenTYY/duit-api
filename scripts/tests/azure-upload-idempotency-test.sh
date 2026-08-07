#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(CDPATH='' cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../lib/backup-common.sh
source "${SCRIPT_DIR}/../lib/backup-common.sh"
# shellcheck source=../lib/azure-upload-common.sh
source "${SCRIPT_DIR}/../lib/azure-upload-common.sh"

test_root="$(mktemp -d "${TMPDIR:-/tmp}/duit-azure-upload-tests.XXXXXX")"
trap 'rm -rf -- "${test_root:?}"' EXIT
local_root="${test_root}/local"
work_root="${test_root}/work"
export FAKE_AZCOPY_ROOT="${test_root}/remote"
mkdir -m 0700 "${local_root}" "${work_root}" "${FAKE_AZCOPY_ROOT}"
AZCOPY_EXECUTABLE="${SCRIPT_DIR}/fake-azcopy.sh"
AZURE_BACKUP_CONTAINER_URL=https://testaccount.blob.core.windows.net/backup
AZURE_UPLOAD_RETRY_COUNT=1
export AZCOPY_EXECUTABLE AZURE_BACKUP_CONTAINER_URL AZURE_UPLOAD_RETRY_COUNT
lock_path="${test_root}/operation.lock"
acquire_recovery_lock "${lock_path}" 0

backup_id=duit-pg-20260101T000000Z-0123456789abcdef
prefix="duit-postgres/${backup_id}"
names=(
    "${prefix}/${backup_id}.manifest.json"
    "${prefix}/${backup_id}.manifest.ed25519"
    "${prefix}/${backup_id}.dump.age"
    "${prefix}/${backup_id}.verification.json"
    "${prefix}/${backup_id}.complete.json"
)
for index in "${!names[@]}"; do
    printf 'synthetic-object-%s\n' "${index}" > "${local_root}/${index}"
done

reset_counters() {
    AZURE_OBJECTS_CREATED=0
    AZURE_OBJECTS_REUSED=0
    AZURE_AMBIGUOUS_WRITES_RECOVERED=0
    unset FAKE_AZCOPY_FAIL_AFTER_WRITE_ONCE_PATTERN FAKE_AZCOPY_FAIL_BEFORE_WRITE_ONCE_PATTERN
}

converge_all() {
    local index expected
    for index in "${!names[@]}"; do
        expected="$(sha256_file "${local_root}/${index}")"
        ensure_remote_object "${local_root}/${index}" "${names[$index]}" "${expected}" "${work_root}/read-${index}"
    done
}

test_count=0
reset_counters
converge_all
[[ "${AZURE_OBJECTS_CREATED}" == 5 && "${AZURE_OBJECTS_REUSED}" == 0 ]]
test_count=$((test_count + 1))

reset_counters
converge_all
[[ "${AZURE_OBJECTS_CREATED}" == 0 && "${AZURE_OBJECTS_REUSED}" == 5 ]]
test_count=$((test_count + 1))

rm -f -- "${FAKE_AZCOPY_ROOT}/backup/${names[2]}" "${FAKE_AZCOPY_ROOT}/backup/${names[4]}"
reset_counters
converge_all
[[ "${AZURE_OBJECTS_CREATED}" == 2 && "${AZURE_OBJECTS_REUSED}" == 3 ]]
test_count=$((test_count + 1))

printf 'conflicting-pre-existing-content\n' > "${FAKE_AZCOPY_ROOT}/backup/${names[1]}"
set +e
(reset_counters; converge_all) >/dev/null 2>&1
conflict_exit=$?
set -e
[[ "${conflict_exit}" == "${DUIT_EXIT_SAFETY}" ]]
[[ "$(cat "${FAKE_AZCOPY_ROOT}/backup/${names[1]}")" == conflicting-pre-existing-content ]]
cp -- "${local_root}/1" "${FAKE_AZCOPY_ROOT}/backup/${names[1]}"
test_count=$((test_count + 1))

rm -f -- "${FAKE_AZCOPY_ROOT}/backup/${names[2]}"
reset_counters
export FAKE_AZCOPY_FAIL_AFTER_WRITE_ONCE_PATTERN=.dump.age
ensure_remote_object "${local_root}/2" "${names[2]}" "$(sha256_file "${local_root}/2")" "${work_root}/ambiguous"
[[ "${AZURE_AMBIGUOUS_WRITES_RECOVERED}" == 1 ]]
test_count=$((test_count + 1))

rm -f -- "${FAKE_AZCOPY_ROOT}/backup/${names[4]}"
reset_counters
export FAKE_AZCOPY_FAIL_BEFORE_WRITE_ONCE_PATTERN=.complete.json
AZURE_UPLOAD_RETRY_COUNT=3
ensure_remote_object "${local_root}/4" "${names[4]}" "$(sha256_file "${local_root}/4")" "${work_root}/marker"
[[ "${AZURE_OBJECTS_CREATED}" == 1 ]]
test_count=$((test_count + 1))

release_recovery_lock
[[ "${test_count}" == 6 ]]
printf '{"schema_version":1,"status":"passed","test_count":6,"failure_category":"none"}\n'
