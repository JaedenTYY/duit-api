#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(CDPATH='' cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(CDPATH='' cd -- "${SCRIPT_DIR}/../.." && pwd)"
# shellcheck source=../lib/backup-common.sh
source "${SCRIPT_DIR}/../lib/backup-common.sh"
load_recovery_tool_lock "${SCRIPT_DIR}/.."

test_root="$(mktemp -d "${TMPDIR:-/tmp}/duit-backup-tests.XXXXXX")"
test_count=0

cleanup() {
    if [[ -d "${test_root}" && ! -L "${test_root}" ]]; then
        rm -rf -- "${test_root:?}"
    fi
}
trap cleanup EXIT

pass() {
    test_count=$((test_count + 1))
}

expect_exit() {
    local expected="$1"
    shift
    set +e
    "$@" > "${test_root}/command.stdout" 2> "${test_root}/command.stderr"
    local actual=$?
    set -e
    [[ "${actual}" -eq "${expected}" ]]
}

verify_recovery_tool_versions
[[ "$(age_encrypted_upper_bound 0)" == 1048576 ]]
[[ "$(age_encrypted_upper_bound 65536)" == 1114144 ]]
[[ "$(age_encrypted_upper_bound 65537)" == 1114177 ]]
pass

printf '{"z":1,"a":{"z":2,"a":3}}\n' > "${test_root}/unordered.json"
canonicalize_json "${test_root}/unordered.json" "${test_root}/canonical.json"
[[ "$(tr -d '\n' < "${test_root}/canonical.json")" == '{"a":{"a":3,"z":2},"z":1}' ]]
assert_canonical_json "${test_root}/canonical.json"
pass

(assert_backup_id 'duit-pg-20260101T000000Z-0123456789abcdef')
expect_exit "${DUIT_EXIT_INTEGRITY}" bash -c \
    "source '${SCRIPT_DIR}/../lib/backup-common.sh'; assert_backup_id '../unsafe'"
pass

mkdir "${test_root}/capacity"
expect_exit "${DUIT_EXIT_CAPACITY}" bash -c \
    "source '${SCRIPT_DIR}/../lib/backup-common.sh'; require_capacity '${test_root}/capacity' 9223372036854775807"
pass

lock_path="${test_root}/operation.lock"
acquire_recovery_lock "${lock_path}" 0
expect_exit "${DUIT_EXIT_BUSY}" bash -c \
    "source '${SCRIPT_DIR}/../lib/backup-common.sh'; acquire_recovery_lock '${lock_path}' 0"
release_recovery_lock
pass

crash_lock_path="${test_root}/crash-operation.lock"
crash_ready="${test_root}/crash-ready"
bash -c "
  set -Eeuo pipefail
  source '${SCRIPT_DIR}/../lib/backup-common.sh'
  acquire_recovery_lock '${crash_lock_path}' 0
  : > '${crash_ready}'
  while :; do sleep 1; done
" &
crash_holder=$!
for _ in {1..50}; do
    [[ -e "${crash_ready}" ]] && break
    sleep 0.1
done
[[ -e "${crash_ready}" ]]
kill -KILL "${crash_holder}"
wait "${crash_holder}" 2>/dev/null || true
acquire_recovery_lock "${crash_lock_path}" 5
release_recovery_lock
pass

plaintext_lock_path="${test_root}/plaintext-operation.lock"
backup_staging="${test_root}/backup-staging"
restore_staging="${test_root}/restore-staging"
mkdir -m 0700 "${backup_staging}" "${restore_staging}"
plaintext_ready="${test_root}/plaintext-ready"
plaintext_backup="${backup_staging}/duit-backup-plaintext-duit-pg-20260101T000000Z-0123456789abcdef.dump.partial"
plaintext_restore="${restore_staging}/duit-restore-plaintext-duit-pg-20260101T000000Z-0123456789abcdef-restore-20260101T000001Z-fedcba9876543210.dump.partial"
bash -c "
  set -Eeuo pipefail
  source '${SCRIPT_DIR}/../lib/backup-common.sh'
  acquire_recovery_lock '${plaintext_lock_path}' 0
  printf sensitive > '${plaintext_backup}'
  printf sensitive > '${plaintext_restore}'
  : > '${plaintext_ready}'
  while :; do sleep 1; done
" &
plaintext_holder=$!
for _ in {1..50}; do
    [[ -e "${plaintext_ready}" ]] && break
    sleep 0.1
done
[[ -s "${plaintext_backup}" && -s "${plaintext_restore}" ]]
kill -KILL "${plaintext_holder}"
wait "${plaintext_holder}" 2>/dev/null || true
acquire_recovery_lock "${plaintext_lock_path}" 5
cleanup_abandoned_plaintext "${backup_staging}" backup
cleanup_abandoned_plaintext "${restore_staging}" restore
[[ ! -e "${plaintext_backup}" && ! -e "${plaintext_restore}" ]]
release_recovery_lock
pass

acquire_recovery_lock "${plaintext_lock_path}" 0
ln -s "${test_root}/unordered.json" "${backup_staging}/duit-backup-plaintext-duit-pg-20260101T000000Z-0123456789abcdef.dump.partial"
expect_exit "${DUIT_EXIT_SAFETY}" bash -c "
  set -Eeuo pipefail
  source '${SCRIPT_DIR}/../lib/backup-common.sh'
  DUIT_RECOVERY_LOCK_OWNED=1
  cleanup_abandoned_plaintext '${backup_staging}' backup
"
rm -f -- "${backup_staging}/duit-backup-plaintext-duit-pg-20260101T000000Z-0123456789abcdef.dump.partial"
release_recovery_lock
pass

printf '{"cluster":"one","flyway":[1,2]}\n' > "${test_root}/metadata.before.json"
printf '{"flyway":[1,2],"cluster":"one"}\n' > "${test_root}/metadata.same.json"
assert_stable_database_metadata "${test_root}/metadata.before.json" "${test_root}/metadata.same.json"
printf '{"cluster":"two","flyway":[1,2]}\n' > "${test_root}/metadata.drifted.json"
expect_exit "${DUIT_EXIT_COMPATIBILITY}" bash -c \
    "source '${SCRIPT_DIR}/../lib/backup-common.sh'; assert_stable_database_metadata '${test_root}/metadata.before.json' '${test_root}/metadata.drifted.json'"
pass

backup_id=duit-pg-20260101T000000Z-0123456789abcdef
generation="${test_root}/${backup_id}"
mkdir "${generation}"
openssl genpkey -algorithm ED25519 -out "${test_root}/private.pem" >/dev/null 2>&1
openssl pkey -in "${test_root}/private.pem" -pubout -out "${test_root}/public.pem" >/dev/null 2>&1
age-keygen -o "${test_root}/identity.txt" >/dev/null 2>&1
age-keygen -y "${test_root}/identity.txt" > "${test_root}/recipient.txt"
printf 'synthetic custom archive stand-in\n' > "${test_root}/plain.dump"
age --encrypt --recipients-file "${test_root}/recipient.txt" \
    --output "${generation}/${backup_id}.dump.age" "${test_root}/plain.dump"
archive_sha="$(sha256_file "${generation}/${backup_id}.dump.age")"
plain_sha="$(sha256_file "${test_root}/plain.dump")"
public_der="${test_root}/public.der"
openssl pkey -pubin -in "${test_root}/public.pem" -outform DER -out "${public_der}"
key_id="$(sha256_file "${public_der}")"
flyway='[{"version":"1","checksum":1,"success":true},{"version":"2","checksum":2,"success":true},{"version":"3","checksum":3,"success":true},{"version":"4","checksum":4,"success":true},{"version":"5","checksum":5,"success":true},{"version":"6","checksum":6,"success":true},{"version":"7","checksum":7,"success":true},{"version":"8","checksum":8,"success":true},{"version":"9","checksum":9,"success":true},{"version":"10","checksum":10,"success":true},{"version":"11","checksum":11,"success":true},{"version":"11.1","checksum":111,"success":true},{"version":"11.2","checksum":112,"success":true}]'
jq --compact-output --sort-keys --null-input \
    --arg backup_id "${backup_id}" --arg archive "${backup_id}.dump.age" \
    --arg archive_sha "${archive_sha}" --arg plain_sha "${plain_sha}" --arg key_id "${key_id}" \
    --arg canonical "${CANONICAL_JSON_ALGORITHM}" --arg encryption "${ARCHIVE_ENCRYPTION_ALGORITHM}" \
    --arg signature "${MANIFEST_SIGNATURE_ALGORITHM}" --arg checksum "${CHECKSUM_ALGORITHM}" \
    --arg age_binary_sha "${AGE_BINARY_SHA256}" --arg jq_binary_sha "${JQ_BINARY_SHA256}" \
    --argjson flyway "${flyway}" \
    '{schema_version:1,backup_id:$backup_id,algorithms:{canonical_json:$canonical,archive_encryption:$encryption,manifest_signature:$signature,checksum:$checksum},key_ids:{manifest_signing:$key_id},tools:{age_version:"1.3.1",age_binary_sha256:$age_binary_sha,jq_version:"1.8.2",jq_binary_sha256:$jq_binary_sha,openssl_version:"OpenSSL 3.0.2 synthetic",openssl_binary_sha256:("0"*64)},source:{postgres_server_version_num:"160013",pg_dump_binary_sha256:("1"*64),pg_restore_binary_sha256:("2"*64),metadata_snapshot_sha256:("3"*64),metadata_stability:"verified-before-and-after-pg-dump",database_size_bytes:1},database:{flyway_required_level:11.2,flyway_history:$flyway,required_extensions:{pgcrypto:"1.3",timescaledb:"2.26.4",vector:"0.8.0"}},archive:{object_file:$archive,sha256:$archive_sha,plaintext_sha256:$plain_sha,plaintext_size_bytes:30}}' \
    > "${generation}/${backup_id}.manifest.json"
openssl pkeyutl -sign -rawin -inkey "${test_root}/private.pem" \
    -in "${generation}/${backup_id}.manifest.json" \
    -out "${generation}/${backup_id}.manifest.ed25519"
jq --compact-output --sort-keys --null-input --arg backup_id "${backup_id}" \
    --arg age_binary_sha "${AGE_BINARY_SHA256}" --arg jq_binary_sha "${JQ_BINARY_SHA256}" \
    '{schema_version:1,backup_id:$backup_id,status:"passed",failure_category:"none",checks:{metadata_stability:"passed-before-and-after-pg-dump"},runtime_tools:{age_binary_sha256:$age_binary_sha,jq_binary_sha256:$jq_binary_sha,pg_dump_binary_sha256:("1"*64),pg_restore_binary_sha256:("2"*64)}}' \
    > "${generation}/${backup_id}.verification.json"

manifest_sha="$(sha256_file "${generation}/${backup_id}.manifest.json")"
signature_sha="$(sha256_file "${generation}/${backup_id}.manifest.ed25519")"
verification_sha="$(sha256_file "${generation}/${backup_id}.verification.json")"
jq --compact-output --sort-keys --null-input \
    --arg backup_id "${backup_id}" --arg prefix "duit-postgres/${backup_id}" \
    --arg manifest "${manifest_sha}" --arg signature "${signature_sha}" \
    --arg archive "${archive_sha}" --arg verification "${verification_sha}" \
    '{schema_version:1,trust:"untrusted-completion-index-v1",backup_id:$backup_id,upload_order:"last",objects:[{role:"signed_manifest",name:($prefix+"/"+$backup_id+".manifest.json"),sha256:$manifest},{role:"manifest_signature",name:($prefix+"/"+$backup_id+".manifest.ed25519"),sha256:$signature},{role:"encrypted_archive",name:($prefix+"/"+$backup_id+".dump.age"),sha256:$archive},{role:"verification_report",name:($prefix+"/"+$backup_id+".verification.json"),sha256:$verification}]}' \
    > "${generation}/${backup_id}.complete.json"

BACKUP_ROOT="${test_root}" BACKUP_LOCK_PATH="${test_root}/verify.lock" \
BACKUP_SIGNING_PUBLIC_KEY="${test_root}/public.pem" \
"${PROJECT_DIR}/scripts/verify-postgres-backup.sh" "${generation}" \
    "${generation}/${backup_id}.complete.json" >/dev/null
pass

cp "${generation}/${backup_id}.complete.json" "${test_root}/wrong-checksum.json"
jq --compact-output --sort-keys \
    '(.objects[] | select(.role == "encrypted_archive") | .sha256) = ("0" * 64)' \
    "${test_root}/wrong-checksum.json" > "${test_root}/wrong-checksum.partial"
mv "${test_root}/wrong-checksum.partial" "${test_root}/wrong-checksum.json"
expect_exit "${DUIT_EXIT_INTEGRITY}" env \
    BACKUP_ROOT="${test_root}" BACKUP_LOCK_PATH="${test_root}/verify.lock" \
    BACKUP_SIGNING_PUBLIC_KEY="${test_root}/public.pem" \
    "${PROJECT_DIR}/scripts/verify-postgres-backup.sh" "${generation}" "${test_root}/wrong-checksum.json"
pass

cp "${generation}/${backup_id}.dump.age" "${test_root}/archive.original"
printf 'corruption' >> "${generation}/${backup_id}.dump.age"
expect_exit "${DUIT_EXIT_INTEGRITY}" env \
    BACKUP_ROOT="${test_root}" BACKUP_LOCK_PATH="${test_root}/verify.lock" \
    BACKUP_SIGNING_PUBLIC_KEY="${test_root}/public.pem" \
    "${PROJECT_DIR}/scripts/verify-postgres-backup.sh" "${generation}" \
    "${generation}/${backup_id}.complete.json"
mv "${test_root}/archive.original" "${generation}/${backup_id}.dump.age"
pass

mv "${generation}/${backup_id}.manifest.json" "${test_root}/manifest.saved"
expect_exit "${DUIT_EXIT_INTEGRITY}" env \
    BACKUP_ROOT="${test_root}" BACKUP_LOCK_PATH="${test_root}/verify.lock" \
    BACKUP_SIGNING_PUBLIC_KEY="${test_root}/public.pem" \
    "${PROJECT_DIR}/scripts/verify-postgres-backup.sh" "${generation}" \
    "${generation}/${backup_id}.complete.json"
mv "${test_root}/manifest.saved" "${generation}/${backup_id}.manifest.json"
pass

[[ "${test_count}" == 13 ]]
printf '{"schema_version":1,"status":"passed","test_count":13,"failure_category":"none"}\n'
