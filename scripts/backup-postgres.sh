#!/usr/bin/env bash
set -Eeuo pipefail
umask 077

SCRIPT_DIR="$(CDPATH='' cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(CDPATH='' cd -- "${SCRIPT_DIR}/.." && pwd)"
# shellcheck source=lib/backup-common.sh
source "${SCRIPT_DIR}/lib/backup-common.sh"
load_recovery_tool_lock "${SCRIPT_DIR}"

BACKUP_ROOT="${BACKUP_ROOT:-${PROJECT_DIR}/backups/postgres}"
BACKUP_STAGING_ROOT="${BACKUP_STAGING_ROOT:-${TMPDIR:-/tmp}/duit-recovery-backup-staging}"
BACKUP_LOCK_PATH="${BACKUP_LOCK_PATH:-${BACKUP_ROOT}/.recovery-operation.lock}"
BACKUP_LOCK_WAIT_SECONDS="${BACKUP_LOCK_WAIT_SECONDS:-30}"
BACKUP_OBJECT_PREFIX="${BACKUP_OBJECT_PREFIX:-duit-postgres}"
BACKUP_SOURCE_ENVIRONMENT="${BACKUP_SOURCE_ENVIRONMENT:-production-small}"
BACKUP_SOURCE_CONTAINER="${BACKUP_SOURCE_CONTAINER:-duit-production-postgres-1}"
BACKUP_DATABASE="${BACKUP_DATABASE:-duit}"
BACKUP_DATABASE_USER="${BACKUP_DATABASE_USER:-duit}"
BACKUP_COMPRESSION="${BACKUP_COMPRESSION:-9}"
BACKUP_DUMP_BOUND_PERCENT="${BACKUP_DUMP_BOUND_PERCENT:-120}"
BACKUP_SAFETY_RESERVE_BYTES="${BACKUP_SAFETY_RESERVE_BYTES:-5368709120}"
BACKUP_AGE_RECIPIENT_FILE="${BACKUP_AGE_RECIPIENT_FILE:-}"
BACKUP_SIGNING_PRIVATE_KEY="${BACKUP_SIGNING_PRIVATE_KEY:-}"
BACKUP_SIGNING_PUBLIC_KEY="${BACKUP_SIGNING_PUBLIC_KEY:-}"
BACKUP_APPLICATION_COMMIT="${BACKUP_APPLICATION_COMMIT:-unknown}"
BACKUP_APPLICATION_VERSION="${BACKUP_APPLICATION_VERSION:-0.0.1-SNAPSHOT}"
BACKUP_METRICS_FILE="${BACKUP_METRICS_FILE:-${BACKUP_ROOT}/metrics/duit-recovery.prom}"

partial_directory=
dump_partial=
started_epoch="$(date -u +%s)"

cleanup() {
    local exit_code=$?
    if [[ -n "${dump_partial}" && -e "${dump_partial}" ]]; then
        safe_remove_owned_regular "${BACKUP_STAGING_ROOT}" "${dump_partial}" || true
    fi
    if [[ -n "${partial_directory}" && -d "${partial_directory}" && ! -L "${partial_directory}" ]]; then
        [[ "${partial_directory}" == "${BACKUP_ROOT}/.partial-duit-pg-"* ]] && \
            rm -rf -- "${partial_directory:?}"
    fi
    release_recovery_lock
    if [[ "${exit_code}" -ne 0 && -d "${BACKUP_ROOT}" ]]; then
        local metric_tmp="${BACKUP_ROOT}/.backup-failure-metrics.$$"
        {
            printf 'duit_backup_last_failure_timestamp_seconds %s\n' "$(date -u +%s)"
            printf 'duit_backup_last_success 0\n'
        } > "${metric_tmp}"
        merge_prometheus_metric_file "${BACKUP_METRICS_FILE}" "${metric_tmp}" || true
        rm -f -- "${metric_tmp}"
    fi
    exit "${exit_code}"
}
trap cleanup EXIT

require_uint BACKUP_COMPRESSION "${BACKUP_COMPRESSION}"
require_uint BACKUP_DUMP_BOUND_PERCENT "${BACKUP_DUMP_BOUND_PERCENT}"
require_uint BACKUP_SAFETY_RESERVE_BYTES "${BACKUP_SAFETY_RESERVE_BYTES}"
((BACKUP_COMPRESSION >= 0 && BACKUP_COMPRESSION <= 9)) || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
[[ "${BACKUP_OBJECT_PREFIX}" =~ ^[a-z0-9][a-z0-9/_-]{0,127}$ ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
[[ "${BACKUP_OBJECT_PREFIX}" != *..* && "${BACKUP_OBJECT_PREFIX}" != */ ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
[[ "${BACKUP_SOURCE_ENVIRONMENT}" =~ ^[a-z0-9][a-z0-9_-]{0,63}$ ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
[[ "${BACKUP_DATABASE}" =~ ^[a-zA-Z_][a-zA-Z0-9_]{0,62}$ ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
[[ "${BACKUP_DATABASE_USER}" =~ ^[a-zA-Z_][a-zA-Z0-9_]{0,62}$ ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"

require_regular_file "${BACKUP_AGE_RECIPIENT_FILE}"
require_owner_only_file "${BACKUP_SIGNING_PRIVATE_KEY}"
require_regular_file "${BACKUP_SIGNING_PUBLIC_KEY}"
require_command docker
require_command od
verify_recovery_tool_versions
ensure_private_directory "${BACKUP_ROOT}"
ensure_private_directory "${BACKUP_STAGING_ROOT}"
acquire_recovery_lock "${BACKUP_LOCK_PATH}" "${BACKUP_LOCK_WAIT_SECONDS}"
cleanup_abandoned_plaintext "${BACKUP_STAGING_ROOT}" backup
cleanup_legacy_plaintext "${BACKUP_ROOT}" backup

docker inspect --type container "${BACKUP_SOURCE_CONTAINER}" >/dev/null 2>&1 || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
[[ "$(docker inspect --format '{{.State.Running}}' "${BACKUP_SOURCE_CONTAINER}")" == true ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"

recipient_count="$(grep -Ev '^[[:space:]]*(#|$)' "${BACKUP_AGE_RECIPIENT_FILE}" | wc -l | tr -d ' ')"
[[ "${recipient_count}" == 1 ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
age_recipient="$(grep -Ev '^[[:space:]]*(#|$)' "${BACKUP_AGE_RECIPIENT_FILE}")"
[[ "${age_recipient}" =~ ^age1[023456789acdefghjklmnpqrstuvwxyz]+$ ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"

public_from_private="$(mktemp "${TMPDIR:-/tmp}/duit-signing-public.XXXXXX")"
trap 'rm -f -- "${public_from_private}"' RETURN
openssl pkey -in "${BACKUP_SIGNING_PRIVATE_KEY}" -pubout -out "${public_from_private}" >/dev/null 2>&1 || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" authenticity "${DUIT_EXIT_AUTHENTICITY}"
expected_public_der="$(mktemp "${TMPDIR:-/tmp}/duit-signing-expected.XXXXXX")"
actual_public_der="$(mktemp "${TMPDIR:-/tmp}/duit-signing-actual.XXXXXX")"
openssl pkey -pubin -in "${BACKUP_SIGNING_PUBLIC_KEY}" -outform DER -out "${expected_public_der}" >/dev/null 2>&1 || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" authenticity "${DUIT_EXIT_AUTHENTICITY}"
openssl pkey -pubin -in "${public_from_private}" -outform DER -out "${actual_public_der}" >/dev/null 2>&1 || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" authenticity "${DUIT_EXIT_AUTHENTICITY}"
cmp -s "${expected_public_der}" "${actual_public_der}" || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" authenticity "${DUIT_EXIT_AUTHENTICITY}"
signing_key_id="$(sha256_file "${expected_public_der}")"
age_key_id="$(printf '%s' "${age_recipient}" | openssl dgst -sha256 -r | awk '{print $1}')"
rm -f -- "${public_from_private}" "${expected_public_der}" "${actual_public_der}"
trap - RETURN

capture_source_metadata() {
    postgres_exec "${BACKUP_SOURCE_CONTAINER}" "${BACKUP_DATABASE_USER}" "${BACKUP_DATABASE}" \
        "SELECT jsonb_build_object(
          'database_size_bytes', pg_database_size(current_database()),
          'postgres_server_version', current_setting('server_version'),
          'postgres_server_version_num', current_setting('server_version_num'),
          'cluster_fingerprint', (SELECT system_identifier::text FROM pg_control_system()),
          'required_extensions', (SELECT jsonb_object_agg(extname, extversion ORDER BY extname) FROM pg_extension WHERE extname IN ('pgcrypto','timescaledb','vector')),
          'flyway_history', (SELECT jsonb_agg(jsonb_build_object('version', version, 'checksum', checksum, 'success', success) ORDER BY installed_rank) FROM flyway_schema_history)
        )::text;"
}

initial_metadata="$(capture_source_metadata)" || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
metadata_preflight="$(jq --compact-output --sort-keys . <<<"${initial_metadata}")" || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" integrity "${DUIT_EXIT_INTEGRITY}"
migration_versions="$(jq -r '[.flyway_history[].version] | join(",")' <<<"${metadata_preflight}")"
case "${migration_versions}" in
    "${DUIT_FLYWAY_LEGACY_VERSIONS}") flyway_level=11.2 ;;
    "${DUIT_FLYWAY_V13_VERSIONS}") flyway_level=13 ;;
    "${DUIT_FLYWAY_V14_VERSIONS}") flyway_level=14 ;;
    "${DUIT_FLYWAY_V15_VERSIONS}") flyway_level=15 ;;
    "${DUIT_FLYWAY_V19_VERSIONS}") flyway_level=19 ;;
    "${DUIT_FLYWAY_V21_VERSIONS}") flyway_level=21 ;;
    "${DUIT_FLYWAY_V22_VERSIONS}") flyway_level=22 ;;
    "${DUIT_FLYWAY_V23_VERSIONS}") flyway_level=23 ;;
    "${DUIT_FLYWAY_V25_VERSIONS}") flyway_level=25 ;;
    "${DUIT_FLYWAY_V27_VERSIONS}") flyway_level=27 ;;
    "${DUIT_FLYWAY_V29_VERSIONS}") flyway_level=29 ;;
    "${DUIT_FLYWAY_CURRENT_VERSIONS}") flyway_level="${DUIT_FLYWAY_CURRENT_LEVEL}" ;;
    *) recovery_fail "${DUIT_STAGE_PREFLIGHT}" compatibility "${DUIT_EXIT_COMPATIBILITY}" ;;
esac
jq --exit-status 'all(.flyway_history[]; .success == true)' \
    <<<"${metadata_preflight}" >/dev/null || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
extensions_json="$(jq --compact-output --sort-keys '.required_extensions' <<<"${metadata_preflight}")"
[[ "$(jq 'length' <<<"${extensions_json}")" == 3 ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
for required_extension in pgcrypto timescaledb vector; do
    jq --exit-status --arg extension "${required_extension}" 'has($extension)' <<<"${extensions_json}" >/dev/null || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
done
flyway_json="$(jq --compact-output --sort-keys '.flyway_history' <<<"${metadata_preflight}")"
database_size="$(jq -r '.database_size_bytes' <<<"${metadata_preflight}")"
server_version="$(jq -r '.postgres_server_version' <<<"${metadata_preflight}")"
server_version_num="$(jq -r '.postgres_server_version_num' <<<"${metadata_preflight}")"
cluster_fingerprint="$(jq -r '.cluster_fingerprint' <<<"${metadata_preflight}")"
require_uint database_size "${database_size}"
require_uint cluster_fingerprint "${cluster_fingerprint}"
pg_dump_version="$(docker exec "${BACKUP_SOURCE_CONTAINER}" pg_dump --version | sed 's/^pg_dump (PostgreSQL) //')"
pg_dump_binary_sha256="$(docker exec "${BACKUP_SOURCE_CONTAINER}" sh -c 'sha256sum "$(command -v pg_dump)"' | awk '{print $1}')"
pg_restore_binary_sha256="$(docker exec "${BACKUP_SOURCE_CONTAINER}" sh -c 'sha256sum "$(command -v pg_restore)"' | awk '{print $1}')"
[[ "${pg_dump_binary_sha256}" =~ ^[0-9a-f]{64}$ && "${pg_restore_binary_sha256}" =~ ^[0-9a-f]{64}$ ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" authenticity "${DUIT_EXIT_AUTHENTICITY}"
openssl_version="$(openssl version)"
openssl_binary_sha256="$(sha256_file "$(resolved_command_path openssl)")"
age_binary_sha256="$(sha256_file "$(resolved_command_path age)")"
jq_binary_sha256="$(sha256_file "$(resolved_command_path jq)")"

dump_upper_bound="$(ceil_percent "${database_size}" "${BACKUP_DUMP_BOUND_PERCENT}")"
encrypted_upper_bound="$(age_encrypted_upper_bound "${dump_upper_bound}")"
staging_required_free="$((dump_upper_bound + BACKUP_SAFETY_RESERVE_BYTES))"
backup_required_free="$((encrypted_upper_bound + BACKUP_SAFETY_RESERVE_BYTES))"
require_capacity "${BACKUP_STAGING_ROOT}" "${staging_required_free}"
require_capacity "${BACKUP_ROOT}" "${backup_required_free}"

timestamp="$(date -u +'%Y%m%dT%H%M%SZ')"
random_suffix="$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')"
backup_id="duit-pg-${timestamp}-${random_suffix}"
assert_backup_id "${backup_id}"
partial_directory="${BACKUP_ROOT}/.partial-${backup_id}"
generation_directory="${BACKUP_ROOT}/${backup_id}"
[[ ! -e "${partial_directory}" && ! -e "${generation_directory}" ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
mkdir -- "${partial_directory}"
chmod 0700 -- "${partial_directory}"

archive_name="${backup_id}.dump.age"
manifest_name="${backup_id}.manifest.json"
signature_name="${backup_id}.manifest.ed25519"
verification_name="${backup_id}.verification.json"
marker_name="${backup_id}.complete.json"
dump_partial="${BACKUP_STAGING_ROOT}/duit-backup-plaintext-${backup_id}.dump.partial"
archive_path="${partial_directory}/${archive_name}"
manifest_path="${partial_directory}/${manifest_name}"
signature_path="${partial_directory}/${signature_name}"
verification_path="${partial_directory}/${verification_name}"
marker_path="${partial_directory}/${marker_name}"

recovery_event "${DUIT_STAGE_DUMP}" started none 0
metadata_before_path="${partial_directory}/metadata.before.json"
metadata_after_path="${partial_directory}/metadata.after.json"
capture_source_metadata | jq --compact-output --sort-keys . > "${metadata_before_path}" || \
    recovery_fail "${DUIT_STAGE_DUMP}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
database_size="$(jq -r '.database_size_bytes' "${metadata_before_path}")"
require_uint database_size "${database_size}"
dump_upper_bound="$(ceil_percent "${database_size}" "${BACKUP_DUMP_BOUND_PERCENT}")"
encrypted_upper_bound="$(age_encrypted_upper_bound "${dump_upper_bound}")"
staging_required_free="$((dump_upper_bound + BACKUP_SAFETY_RESERVE_BYTES))"
backup_required_free="$((encrypted_upper_bound + BACKUP_SAFETY_RESERVE_BYTES))"
require_capacity "${BACKUP_STAGING_ROOT}" "${staging_required_free}"
require_capacity "${BACKUP_ROOT}" "${backup_required_free}"
docker exec "${BACKUP_SOURCE_CONTAINER}" pg_dump \
    --username="${BACKUP_DATABASE_USER}" \
    --dbname="${BACKUP_DATABASE}" \
    --no-password \
    --format=custom \
    --compress="${BACKUP_COMPRESSION}" > "${dump_partial}" || \
    recovery_fail "${DUIT_STAGE_DUMP}" backup "${DUIT_EXIT_BACKUP}"
capture_source_metadata | jq --compact-output --sort-keys . > "${metadata_after_path}" || \
    recovery_fail "${DUIT_STAGE_DUMP}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
assert_stable_database_metadata "${metadata_before_path}" "${metadata_after_path}"
metadata_snapshot_sha256="$(sha256_file "${metadata_before_path}")"
extensions_json="$(jq --compact-output --sort-keys '.required_extensions' "${metadata_before_path}")"
flyway_json="$(jq --compact-output --sort-keys '.flyway_history' "${metadata_before_path}")"
database_size="$(jq -r '.database_size_bytes' "${metadata_before_path}")"
server_version="$(jq -r '.postgres_server_version' "${metadata_before_path}")"
server_version_num="$(jq -r '.postgres_server_version_num' "${metadata_before_path}")"
cluster_fingerprint="$(jq -r '.cluster_fingerprint' "${metadata_before_path}")"
rm -f -- "${metadata_after_path}"
[[ -s "${dump_partial}" ]] || recovery_fail "${DUIT_STAGE_DUMP}" backup "${DUIT_EXIT_BACKUP}"
chmod 0600 -- "${dump_partial}"
plaintext_size="$(file_size_bytes "${dump_partial}")"
plaintext_sha256="$(sha256_file "${dump_partial}")"

docker exec -i "${BACKUP_SOURCE_CONTAINER}" pg_restore --list < "${dump_partial}" >/dev/null || \
    recovery_fail "${DUIT_STAGE_ARCHIVE_INSPECTION}" integrity "${DUIT_EXIT_INTEGRITY}"
recovery_event "${DUIT_STAGE_ARCHIVE_INSPECTION}" passed none 0

age --encrypt --recipients-file "${BACKUP_AGE_RECIPIENT_FILE}" \
    --output "${archive_path}.partial" "${dump_partial}" || \
    recovery_fail "${DUIT_STAGE_ENCRYPTION}" backup "${DUIT_EXIT_BACKUP}"
chmod 0600 -- "${archive_path}.partial"
mv -- "${archive_path}.partial" "${archive_path}"
grep -a -m1 -q '^-> X25519 ' "${archive_path}" || \
    recovery_fail "${DUIT_STAGE_ENCRYPTION}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
archive_size="$(file_size_bytes "${archive_path}")"
archive_sha256="$(sha256_file "${archive_path}")"

created_at="$(date -u +'%Y-%m-%dT%H:%M:%SZ')"
raw_manifest="${partial_directory}/manifest.raw.json"
jq --null-input \
    --arg backup_id "${backup_id}" \
    --arg created_at "${created_at}" \
    --arg canonical_json "${CANONICAL_JSON_ALGORITHM}" \
    --arg encryption "${ARCHIVE_ENCRYPTION_ALGORITHM}" \
    --arg signature "${MANIFEST_SIGNATURE_ALGORITHM}" \
    --arg checksum "${CHECKSUM_ALGORITHM}" \
    --arg age_key_id "${age_key_id}" \
    --arg signing_key_id "${signing_key_id}" \
    --arg application_commit "${BACKUP_APPLICATION_COMMIT}" \
    --arg application_version "${BACKUP_APPLICATION_VERSION}" \
    --arg source_environment "${BACKUP_SOURCE_ENVIRONMENT}" \
    --arg server_version "${server_version}" \
    --arg server_version_num "${server_version_num}" \
    --arg pg_dump_version "${pg_dump_version}" \
    --arg pg_dump_binary_sha256 "${pg_dump_binary_sha256}" \
    --arg pg_restore_binary_sha256 "${pg_restore_binary_sha256}" \
    --arg age_version "${AGE_VERSION}" \
    --arg age_binary_sha256 "${age_binary_sha256}" \
    --arg jq_version "${JQ_VERSION}" \
    --arg jq_binary_sha256 "${jq_binary_sha256}" \
    --arg openssl_version "${openssl_version}" \
    --arg openssl_binary_sha256 "${openssl_binary_sha256}" \
    --arg cluster_fingerprint "${cluster_fingerprint}" \
    --arg metadata_snapshot_sha256 "${metadata_snapshot_sha256}" \
    --arg archive_name "${archive_name}" \
    --arg archive_sha256 "${archive_sha256}" \
    --arg plaintext_sha256 "${plaintext_sha256}" \
    --argjson extensions "${extensions_json}" \
    --argjson flyway_level "${flyway_level}" \
    --argjson flyway "${flyway_json}" \
    --argjson database_size "${database_size}" \
    --argjson plaintext_size "${plaintext_size}" \
    --argjson archive_size "${archive_size}" \
    --argjson dump_upper_bound "${dump_upper_bound}" \
    --argjson encrypted_upper_bound "${encrypted_upper_bound}" \
    --argjson staging_required_free "${staging_required_free}" \
    --argjson reserve "${BACKUP_SAFETY_RESERVE_BYTES}" \
    --argjson required_free "${backup_required_free}" \
    '{
      schema_version: 1,
      backup_id: $backup_id,
      created_at_utc: $created_at,
      algorithms: {
        canonical_json: $canonical_json,
        archive_encryption: $encryption,
        manifest_signature: $signature,
        checksum: $checksum
      },
      key_ids: {age_recipient: $age_key_id, manifest_signing: $signing_key_id},
      tools: {
        age_version: $age_version,
        age_binary_sha256: $age_binary_sha256,
        jq_version: $jq_version,
        jq_binary_sha256: $jq_binary_sha256,
        openssl_version: $openssl_version,
        openssl_binary_sha256: $openssl_binary_sha256
      },
      application: {version: $application_version, commit: $application_commit},
      source: {
        environment_id: $source_environment,
        postgres_server_version: $server_version,
        postgres_server_version_num: $server_version_num,
        pg_dump_version: $pg_dump_version,
        pg_dump_binary_sha256: $pg_dump_binary_sha256,
        pg_restore_binary_sha256: $pg_restore_binary_sha256,
        cluster_fingerprint: $cluster_fingerprint,
        database_size_bytes: $database_size,
        metadata_snapshot_sha256: $metadata_snapshot_sha256,
        metadata_stability: "verified-before-and-after-pg-dump"
      },
      database: {
        format: "pg_dump-custom-v1",
        flyway_required_level: $flyway_level,
        flyway_history: $flyway,
        required_extensions: $extensions
      },
      archive: {
        object_file: $archive_name,
        size_bytes: $archive_size,
        sha256: $archive_sha256,
        plaintext_size_bytes: $plaintext_size,
        plaintext_sha256: $plaintext_sha256,
        compression_level: '${BACKUP_COMPRESSION}'
      },
      capacity_model: {
        dump_upper_bound_bytes: $dump_upper_bound,
        encrypted_upper_bound_bytes: $encrypted_upper_bound,
        staging_required_free_bytes: $staging_required_free,
        read_back_bytes: $archive_size,
        safety_reserve_bytes: $reserve,
        backup_required_free_bytes: $required_free,
        formulas_version: "duit-capacity-v1"
      },
      included_state: [
        "postgresql-authoritative-business-data",
        ("flyway-schema-history-v1-v" + ($flyway_level | tostring)),
        "shared-categories-and-merchants",
        "encrypted-gmail-provider-credential-representation"
      ],
      exclusions: [
        "redis-all-key-families",
        "privacy-export-zip-files",
        "temporary-receipt-and-statement-content",
        "application-logs",
        "environment-and-secret-files",
        "provider-credentials-outside-postgresql"
      ]
    }' > "${raw_manifest}" || recovery_fail "${DUIT_STAGE_MANIFEST}" backup "${DUIT_EXIT_BACKUP}"
canonicalize_json "${raw_manifest}" "${manifest_path}"
rm -f -- "${raw_manifest}"

openssl pkeyutl -sign -rawin \
    -inkey "${BACKUP_SIGNING_PRIVATE_KEY}" \
    -in "${manifest_path}" \
    -out "${signature_path}.partial" >/dev/null 2>&1 || \
    recovery_fail "${DUIT_STAGE_SIGNATURE}" authenticity "${DUIT_EXIT_AUTHENTICITY}"
chmod 0600 -- "${signature_path}.partial"
mv -- "${signature_path}.partial" "${signature_path}"
[[ "$(file_size_bytes "${signature_path}")" == 64 ]] || \
    recovery_fail "${DUIT_STAGE_SIGNATURE}" authenticity "${DUIT_EXIT_AUTHENTICITY}"
openssl pkeyutl -verify -rawin -pubin \
    -inkey "${BACKUP_SIGNING_PUBLIC_KEY}" \
    -sigfile "${signature_path}" \
    -in "${manifest_path}" >/dev/null 2>&1 || \
    recovery_fail "${DUIT_STAGE_SIGNATURE}" authenticity "${DUIT_EXIT_AUTHENTICITY}"

finished_epoch="$(date -u +%s)"
duration_seconds="$((finished_epoch - started_epoch))"
raw_verification="${partial_directory}/verification.raw.json"
jq --null-input \
    --arg backup_id "${backup_id}" \
    --arg verified_at "$(date -u +'%Y-%m-%dT%H:%M:%SZ')" \
    --arg age_binary_sha256 "${age_binary_sha256}" \
    --arg jq_binary_sha256 "${jq_binary_sha256}" \
    --arg pg_dump_binary_sha256 "${pg_dump_binary_sha256}" \
    --arg pg_restore_binary_sha256 "${pg_restore_binary_sha256}" \
    --argjson duration "${duration_seconds}" \
    '{
      schema_version: 1,
      backup_id: $backup_id,
      status: "passed",
      verified_at_utc: $verified_at,
      duration_seconds: $duration,
      checks: {
        custom_archive_list: "passed-before-encryption",
        encrypted_archive_header: "age-x25519-v1",
        manifest_canonical_json: "passed",
        manifest_signature: "passed",
        extension_inventory: "passed",
        flyway_v1_v11: "passed",
        metadata_stability: "passed-before-and-after-pg-dump"
      },
      runtime_tools: {
        age_binary_sha256: $age_binary_sha256,
        jq_binary_sha256: $jq_binary_sha256,
        pg_dump_binary_sha256: $pg_dump_binary_sha256,
        pg_restore_binary_sha256: $pg_restore_binary_sha256
      },
      full_restore: "not-performed-by-backup-command",
      failure_category: "none"
    }' > "${raw_verification}"
canonicalize_json "${raw_verification}" "${verification_path}"
rm -f -- "${raw_verification}"

manifest_sha256="$(sha256_file "${manifest_path}")"
signature_sha256="$(sha256_file "${signature_path}")"
verification_sha256="$(sha256_file "${verification_path}")"
raw_marker="${partial_directory}/marker.raw.json"
jq --null-input \
    --arg backup_id "${backup_id}" \
    --arg object_prefix "${BACKUP_OBJECT_PREFIX}/${backup_id}" \
    --arg manifest_name "${manifest_name}" \
    --arg manifest_sha256 "${manifest_sha256}" \
    --arg signature_name "${signature_name}" \
    --arg signature_sha256 "${signature_sha256}" \
    --arg archive_name "${archive_name}" \
    --arg archive_sha256 "${archive_sha256}" \
    --arg verification_name "${verification_name}" \
    --arg verification_sha256 "${verification_sha256}" \
    '{
      schema_version: 1,
      trust: "untrusted-completion-index-v1",
      backup_id: $backup_id,
      upload_order: "last",
      objects: [
        {role: "signed_manifest", name: ($object_prefix + "/" + $manifest_name), sha256: $manifest_sha256},
        {role: "manifest_signature", name: ($object_prefix + "/" + $signature_name), sha256: $signature_sha256},
        {role: "encrypted_archive", name: ($object_prefix + "/" + $archive_name), sha256: $archive_sha256},
        {role: "verification_report", name: ($object_prefix + "/" + $verification_name), sha256: $verification_sha256}
      ]
    }' > "${raw_marker}"
canonicalize_json "${raw_marker}" "${marker_path}"
rm -f -- "${raw_marker}"

safe_remove_owned_regular "${BACKUP_STAGING_ROOT}" "${dump_partial}"
dump_partial=
rm -f -- "${metadata_before_path}"
chmod 0600 -- "${partial_directory}"/*
mv -- "${partial_directory}" "${generation_directory}"
partial_directory=

pointer_partial="${BACKUP_ROOT}/last-successful-backup-id.partial.$$"
printf '%s\n' "${backup_id}" > "${pointer_partial}"
chmod 0600 -- "${pointer_partial}"
mv -- "${pointer_partial}" "${BACKUP_ROOT}/last-successful-backup-id"

metric_tmp="${BACKUP_ROOT}/.backup-success-metrics.$$"
{
    printf 'duit_backup_last_success_timestamp_seconds %s\n' "${finished_epoch}"
    printf 'duit_backup_last_success 1\n'
    printf 'duit_backup_duration_seconds %s\n' "${duration_seconds}"
    printf 'duit_backup_size_bytes %s\n' "${archive_size}"
    printf 'duit_backup_verification_status 1\n'
    printf 'duit_backup_age_seconds 0\n'
} > "${metric_tmp}"
merge_prometheus_metric_file "${BACKUP_METRICS_FILE}" "${metric_tmp}"
rm -f -- "${metric_tmp}"

recovery_event "${DUIT_STAGE_COMPLETE}" passed none 0
printf '%s\n' "${generation_directory}"
