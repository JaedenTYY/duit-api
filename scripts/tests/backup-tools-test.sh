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
flyway='[{"version":"1","checksum":1},{"version":"2","checksum":2},{"version":"3","checksum":3},{"version":"4","checksum":4},{"version":"5","checksum":5},{"version":"6","checksum":6},{"version":"7","checksum":7},{"version":"8","checksum":8},{"version":"9","checksum":9},{"version":"10","checksum":10},{"version":"11","checksum":11}]'
jq --compact-output --sort-keys --null-input \
    --arg backup_id "${backup_id}" --arg archive "${backup_id}.dump.age" \
    --arg archive_sha "${archive_sha}" --arg plain_sha "${plain_sha}" --arg key_id "${key_id}" \
    --arg canonical "${CANONICAL_JSON_ALGORITHM}" --arg encryption "${ARCHIVE_ENCRYPTION_ALGORITHM}" \
    --arg signature "${MANIFEST_SIGNATURE_ALGORITHM}" --arg checksum "${CHECKSUM_ALGORITHM}" \
    --argjson flyway "${flyway}" \
    '{schema_version:1,backup_id:$backup_id,algorithms:{canonical_json:$canonical,archive_encryption:$encryption,manifest_signature:$signature,checksum:$checksum},key_ids:{manifest_signing:$key_id},tools:{age_version:"1.3.1",jq_version:"1.8.2",openssl_version:"OpenSSL 3.0.2 synthetic",openssl_binary_sha256:("0"*64)},source:{postgres_server_version_num:"160013",database_size_bytes:1},database:{flyway_required_level:11,flyway_history:$flyway,required_extensions:{pgcrypto:"1.3",timescaledb:"2.26.4",vector:"0.8.0"}},archive:{object_file:$archive,sha256:$archive_sha,plaintext_sha256:$plain_sha,plaintext_size_bytes:30}}' \
    > "${generation}/${backup_id}.manifest.json"
openssl pkeyutl -sign -rawin -inkey "${test_root}/private.pem" \
    -in "${generation}/${backup_id}.manifest.json" \
    -out "${generation}/${backup_id}.manifest.ed25519"
jq --compact-output --sort-keys --null-input --arg backup_id "${backup_id}" \
    '{schema_version:1,backup_id:$backup_id,status:"passed",failure_category:"none"}' \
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

[[ "${test_count}" == 9 ]]
printf '{"schema_version":1,"status":"passed","test_count":9,"failure_category":"none"}\n'
