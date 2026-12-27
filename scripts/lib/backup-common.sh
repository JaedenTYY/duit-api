#!/usr/bin/env bash

# Shared fail-closed primitives for Duit backup and recovery commands.
# Callers must enable: set -Eeuo pipefail
# shellcheck disable=SC2034 # Constants are consumed by scripts that source this library.

readonly DUIT_EXIT_USAGE=2
readonly DUIT_EXIT_CONFIGURATION=10
readonly DUIT_EXIT_BUSY=11
readonly DUIT_EXIT_SAFETY=12
readonly DUIT_EXIT_CAPACITY=13
readonly DUIT_EXIT_INTEGRITY=20
readonly DUIT_EXIT_AUTHENTICITY=21
readonly DUIT_EXIT_COMPATIBILITY=22
readonly DUIT_EXIT_INFRASTRUCTURE=30
readonly DUIT_EXIT_BACKUP=40
readonly DUIT_EXIT_UPLOAD=41
readonly DUIT_EXIT_RESTORE=42
readonly DUIT_EXIT_VALIDATION=43
readonly DUIT_EXIT_PRIVACY_BLOCKED=50

readonly DUIT_STAGE_PREFLIGHT=preflight
readonly DUIT_STAGE_LOCK=lock
readonly DUIT_STAGE_DUMP=dump
readonly DUIT_STAGE_ARCHIVE_INSPECTION=archive_inspection
readonly DUIT_STAGE_ENCRYPTION=encryption
readonly DUIT_STAGE_MANIFEST=manifest
readonly DUIT_STAGE_SIGNATURE=signature
readonly DUIT_STAGE_ARTIFACT_VERIFICATION=artifact_verification
readonly DUIT_STAGE_UPLOAD=upload
readonly DUIT_STAGE_READ_BACK=read_back
readonly DUIT_STAGE_COMPLETION_MARKER=completion_marker
readonly DUIT_STAGE_TARGET_VALIDATION=target_validation
readonly DUIT_STAGE_DECRYPTION=decryption
readonly DUIT_STAGE_RESTORE=restore
readonly DUIT_STAGE_FLYWAY_VALIDATION=flyway_validation
readonly DUIT_STAGE_INTEGRITY_ASSERTIONS=integrity_assertions
readonly DUIT_STAGE_APPLICATION_SMOKE=application_smoke
readonly DUIT_STAGE_PRIVACY_RECONCILIATION=privacy_reconciliation
readonly DUIT_STAGE_RETENTION=retention
readonly DUIT_STAGE_COMPLETE=complete

readonly DUIT_FLYWAY_LEGACY_VERSIONS='1,2,3,4,5,6,7,8,9,10,11,11.1,11.2'
readonly DUIT_FLYWAY_V13_VERSIONS='1,2,3,4,5,6,7,8,9,10,11,11.1,11.2,13'
readonly DUIT_FLYWAY_V14_VERSIONS='1,2,3,4,5,6,7,8,9,10,11,11.1,11.2,13,14'
readonly DUIT_FLYWAY_V15_VERSIONS='1,2,3,4,5,6,7,8,9,10,11,11.1,11.2,13,14,15'
readonly DUIT_FLYWAY_V19_VERSIONS='1,2,3,4,5,6,7,8,9,10,11,11.1,11.2,13,14,15,16,17,18,19'
readonly DUIT_FLYWAY_V21_VERSIONS='1,2,3,4,5,6,7,8,9,10,11,11.1,11.2,13,14,15,16,17,18,19,20,21'
readonly DUIT_FLYWAY_V22_VERSIONS='1,2,3,4,5,6,7,8,9,10,11,11.1,11.2,13,14,15,16,17,18,19,20,21,22'
readonly DUIT_FLYWAY_V23_VERSIONS='1,2,3,4,5,6,7,8,9,10,11,11.1,11.2,13,14,15,16,17,18,19,20,21,22,23'
readonly DUIT_FLYWAY_V25_VERSIONS='1,2,3,4,5,6,7,8,9,10,11,11.1,11.2,13,14,15,16,17,18,19,20,21,22,23,24,25'
readonly DUIT_FLYWAY_V27_VERSIONS='1,2,3,4,5,6,7,8,9,10,11,11.1,11.2,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27'
readonly DUIT_FLYWAY_V29_VERSIONS='1,2,3,4,5,6,7,8,9,10,11,11.1,11.2,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27,28,29'
readonly DUIT_FLYWAY_CURRENT_VERSIONS='1,2,3,4,5,6,7,8,9,10,11,11.1,11.2,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27,28,29,30'
readonly DUIT_FLYWAY_CURRENT_LEVEL=30

DUIT_RECOVERY_LOCK_OWNED=0
DUIT_RECOVERY_LOCK_FILE=
DUIT_RECOVERY_LOCK_KEEPER_PID=

recovery_event() {
    local stage="$1"
    local status="$2"
    local category="$3"
    local exit_code="$4"

    # Values are internal enums, never exception strings or user data.
    printf '{"schema_version":1,"stage":"%s","status":"%s","category":"%s","exit_code":%s}\n' \
        "${stage}" "${status}" "${category}" "${exit_code}"
}

recovery_fail() {
    local stage="$1"
    local category="$2"
    local exit_code="$3"
    recovery_event "${stage}" failed "${category}" "${exit_code}" >&2
    exit "${exit_code}"
}

require_command() {
    command -v "$1" >/dev/null 2>&1 || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
}

require_regular_file() {
    local path="$1"
    [[ -f "${path}" && ! -L "${path}" ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
}

require_owner_only_file() {
    local path="$1"
    local permissions
    require_regular_file "${path}"
    if permissions="$(stat -c '%A' "${path}" 2>/dev/null)"; then
        :
    else
        permissions="$(stat -f '%Sp' "${path}")"
    fi
    [[ "${permissions}" =~ ^-r[w-]-------$ ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
}

require_uint() {
    [[ "$2" =~ ^[0-9]+$ ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
}

sha256_file() {
    local path="$1"
    local digest
    if command -v sha256sum >/dev/null 2>&1; then
        digest="$(sha256sum -- "${path}" | awk '{print $1}')"
    elif command -v shasum >/dev/null 2>&1; then
        digest="$(shasum -a 256 -- "${path}" | awk '{print $1}')"
    else
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
    fi
    [[ "${digest}" =~ ^[0-9a-f]{64}$ ]] || \
        recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" integrity "${DUIT_EXIT_INTEGRITY}"
    printf '%s\n' "${digest}"
}

file_size_bytes() {
    local path="$1"
    if stat -c '%s' "${path}" >/dev/null 2>&1; then
        stat -c '%s' "${path}"
    else
        stat -f '%z' "${path}"
    fi
}

disk_available_bytes() {
    local path="$1"
    local blocks
    blocks="$(df -Pk "${path}" | awk 'NR == 2 {print $4}')"
    [[ "${blocks}" =~ ^[0-9]+$ ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
    printf '%s\n' "$((blocks * 1024))"
}

ceil_percent() {
    local bytes="$1"
    local percent="$2"
    printf '%s\n' "$(((bytes * percent + 99) / 100))"
}

age_encrypted_upper_bound() {
    local plaintext_bytes="$1"
    # age v1 chunks are at most 64 KiB. This deliberately allocates 32 bytes
    # per chunk plus a 1 MiB header/reserve bound, exceeding current overhead.
    printf '%s\n' "$((plaintext_bytes + ((plaintext_bytes + 65535) / 65536) * 32 + 1048576))"
}

require_capacity() {
    local path="$1"
    local required_bytes="$2"
    local available_bytes
    available_bytes="$(disk_available_bytes "${path}")"
    ((available_bytes >= required_bytes)) || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" capacity "${DUIT_EXIT_CAPACITY}"
}

ensure_private_directory() {
    local path="$1"
    [[ ! -L "${path}" ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
    mkdir -p -- "${path}"
    chmod 0700 -- "${path}"
    [[ -d "${path}" && ! -L "${path}" ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
    [[ "$(path_owner_uid "${path}")" == "$(id -u)" ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
}

path_owner_uid() {
    local path="$1"
    if stat -c '%u' -- "${path}" >/dev/null 2>&1; then
        stat -c '%u' -- "${path}"
    else
        stat -f '%u' -- "${path}"
    fi
}

normalized_directory() {
    local path="$1"
    [[ -d "${path}" && ! -L "${path}" ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
    (CDPATH='' cd -P -- "${path}" && pwd)
}

safe_remove_owned_regular() {
    local expected_root="$1"
    local candidate="$2"
    local normalized_root normalized_parent

    [[ "${DUIT_RECOVERY_LOCK_OWNED}" -eq 1 ]] || \
        recovery_fail "${DUIT_STAGE_LOCK}" safety "${DUIT_EXIT_SAFETY}"
    [[ -e "${candidate}" || -L "${candidate}" ]] || return 0
    [[ -f "${candidate}" && ! -L "${candidate}" ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
    [[ "$(path_owner_uid "${candidate}")" == "$(id -u)" ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
    normalized_root="$(normalized_directory "${expected_root}")"
    normalized_parent="$(normalized_directory "$(dirname -- "${candidate}")")"
    [[ "${normalized_parent}" == "${normalized_root}" ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
    rm -f -- "${candidate}"
}

cleanup_abandoned_plaintext() {
    local staging_root="$1"
    local kind="$2"
    local candidate basename
    local -a candidates=()

    [[ "${DUIT_RECOVERY_LOCK_OWNED}" -eq 1 ]] || \
        recovery_fail "${DUIT_STAGE_LOCK}" safety "${DUIT_EXIT_SAFETY}"
    ensure_private_directory "${staging_root}"
    shopt -s nullglob
    case "${kind}" in
        backup) candidates=("${staging_root}"/duit-backup-plaintext-*.dump.partial) ;;
        restore) candidates=("${staging_root}"/duit-restore-plaintext-*.dump.partial) ;;
        *) recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}" ;;
    esac
    shopt -u nullglob

    for candidate in "${candidates[@]}"; do
        basename="$(basename -- "${candidate}")"
        case "${kind}" in
            backup)
                [[ "${basename}" =~ ^duit-backup-plaintext-duit-pg-[0-9]{8}T[0-9]{6}Z-[0-9a-f]{16}[.]dump[.]partial$ ]] || \
                    recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
                ;;
            restore)
                [[ "${basename}" =~ ^duit-restore-plaintext-duit-pg-[0-9]{8}T[0-9]{6}Z-[0-9a-f]{16}-restore-[0-9]{8}T[0-9]{6}Z-[0-9a-f]{16}[.]dump[.]partial$ ]] || \
                    recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
                ;;
        esac
        safe_remove_owned_regular "${staging_root}" "${candidate}"
    done
}

cleanup_legacy_plaintext() {
    local root="$1"
    local kind="$2"
    local candidate basename
    local -a candidates=()

    [[ "${DUIT_RECOVERY_LOCK_OWNED}" -eq 1 ]] || \
        recovery_fail "${DUIT_STAGE_LOCK}" safety "${DUIT_EXIT_SAFETY}"
    ensure_private_directory "${root}"
    shopt -s nullglob
    case "${kind}" in
        backup) candidates=("${root}"/.partial-duit-pg-*/duit-pg-*.dump.partial) ;;
        restore) candidates=("${root}"/.duit-pg-*.dump.partial.*) ;;
        *) recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}" ;;
    esac
    shopt -u nullglob

    for candidate in "${candidates[@]}"; do
        basename="$(basename -- "${candidate}")"
        case "${kind}" in
            backup)
                [[ "${basename}" =~ ^duit-pg-[0-9]{8}T[0-9]{6}Z-[0-9a-f]{16}[.]dump[.]partial$ ]] || \
                    recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
                [[ "$(basename -- "$(dirname -- "${candidate}")")" == ".partial-${basename%.dump.partial}" ]] || \
                    recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
                [[ -d "$(dirname -- "${candidate}")" && ! -L "$(dirname -- "${candidate}")" ]] || \
                    recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
                [[ "$(path_owner_uid "$(dirname -- "${candidate}")")" == "$(id -u)" ]] || \
                    recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
                safe_remove_owned_regular "$(dirname -- "${candidate}")" "${candidate}"
                ;;
            restore)
                [[ "${basename}" =~ ^[.]duit-pg-[0-9]{8}T[0-9]{6}Z-[0-9a-f]{16}[.]dump[.]partial[.][0-9]+$ ]] || \
                    recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
                safe_remove_owned_regular "${root}" "${candidate}"
                ;;
        esac
    done
}

acquire_recovery_lock() {
    local lock_path="$1"
    local wait_seconds="${2:-30}"
    local started="${SECONDS}"
    local lock_parent lock_basename lock_keeper_pid lock_signal lock_status lock_random poll

    require_uint lock_wait_seconds "${wait_seconds}"
    lock_parent="$(dirname -- "${lock_path}")"
    ensure_private_directory "${lock_parent}"
    lock_basename="$(basename -- "${lock_path}")"
    [[ "${lock_basename}" =~ ^[a-zA-Z0-9._-]{1,128}$ ]] || \
        recovery_fail "${DUIT_STAGE_LOCK}" safety "${DUIT_EXIT_SAFETY}"
    [[ ! -L "${lock_path}" ]] || \
        recovery_fail "${DUIT_STAGE_LOCK}" safety "${DUIT_EXIT_SAFETY}"
    if [[ ! -e "${lock_path}" ]]; then
        (umask 077 && : > "${lock_path}")
    fi
    [[ -f "${lock_path}" && ! -L "${lock_path}" ]] || \
        recovery_fail "${DUIT_STAGE_LOCK}" safety "${DUIT_EXIT_SAFETY}"
    [[ "$(path_owner_uid "${lock_path}")" == "$(id -u)" ]] || \
        recovery_fail "${DUIT_STAGE_LOCK}" safety "${DUIT_EXIT_SAFETY}"
    chmod 0600 -- "${lock_path}"
    require_command perl
    while true; do
        lock_random="$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n')"
        lock_status="${lock_parent}/.duit-lock-status-$$-${lock_random}"
        perl -MFcntl=:flock -e '
          my ($path, $status, $parent) = @ARGV;
          open(my $lock, ">>", $path) or exit 2;
          my $state = flock($lock, LOCK_EX | LOCK_NB) ? "acquired" : "busy";
          open(my $result, ">", $status) or exit 2;
          chmod(0600, $status);
          print {$result} "$state\n";
          close($result);
          exit 1 if $state eq "busy";
          while (getppid() == $parent) { select(undef, undef, undef, 0.1); }
        ' "${lock_path}" "${lock_status}" "$$" &
        lock_keeper_pid=$!
        lock_signal=
        for poll in {1..100}; do
            if [[ -f "${lock_status}" && ! -L "${lock_status}" ]]; then
                lock_signal="$(tr -d '\n' < "${lock_status}")"
                break
            fi
            kill -0 "${lock_keeper_pid}" 2>/dev/null || break
            sleep 0.01
        done
        if [[ -e "${lock_status}" ]]; then
            [[ -f "${lock_status}" && ! -L "${lock_status}" \
                && "$(path_owner_uid "${lock_status}")" == "$(id -u)" ]] || \
                recovery_fail "${DUIT_STAGE_LOCK}" safety "${DUIT_EXIT_SAFETY}"
            rm -f -- "${lock_status}"
        fi
        if [[ "${lock_signal}" == acquired ]]; then
            DUIT_RECOVERY_LOCK_KEEPER_PID="${lock_keeper_pid}"
            break
        fi
        wait "${lock_keeper_pid}" 2>/dev/null || true
        if ((SECONDS - started >= wait_seconds)); then
            recovery_fail "${DUIT_STAGE_LOCK}" busy "${DUIT_EXIT_BUSY}"
        fi
        sleep 1
    done
    DUIT_RECOVERY_LOCK_FILE="${lock_path}"
    DUIT_RECOVERY_LOCK_OWNED=1
}

release_recovery_lock() {
    if [[ "${DUIT_RECOVERY_LOCK_OWNED}" -eq 1 ]]; then
        if [[ "${DUIT_RECOVERY_LOCK_KEEPER_PID}" =~ ^[0-9]+$ ]]; then
            kill -TERM "${DUIT_RECOVERY_LOCK_KEEPER_PID}" 2>/dev/null || true
            wait "${DUIT_RECOVERY_LOCK_KEEPER_PID}" 2>/dev/null || true
        fi
        DUIT_RECOVERY_LOCK_FILE=
        DUIT_RECOVERY_LOCK_KEEPER_PID=
        DUIT_RECOVERY_LOCK_OWNED=0
    fi
}

load_recovery_tool_lock() {
    local script_root="$1"
    local lock_file="${script_root}/recovery-tools.lock"
    require_regular_file "${lock_file}"
    # shellcheck disable=SC1090
    source "${lock_file}"
}

resolved_command_path() {
    local command_name="$1"
    local command_path
    require_command "${command_name}"
    command_path="$(command -v "${command_name}")"
    perl -MCwd=abs_path -e '
      my $resolved = abs_path($ARGV[0]);
      defined($resolved) && -f $resolved or exit 1;
      print $resolved;
    ' "${command_path}" || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
}

verify_locked_executable() {
    local command_name="$1"
    local expected_sha256="$2"
    local resolved_path
    [[ "${expected_sha256}" =~ ^[0-9a-f]{64}$ ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" configuration "${DUIT_EXIT_CONFIGURATION}"
    resolved_path="$(resolved_command_path "${command_name}")"
    [[ "$(sha256_file "${resolved_path}")" == "${expected_sha256}" ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" authenticity "${DUIT_EXIT_AUTHENTICITY}"
}

assert_stable_database_metadata() {
    local before_path="$1"
    local after_path="$2"
    local before_canonical after_canonical
    require_regular_file "${before_path}"
    require_regular_file "${after_path}"
    before_canonical="$(jq --compact-output --sort-keys . "${before_path}")" || \
        recovery_fail "${DUIT_STAGE_DUMP}" integrity "${DUIT_EXIT_INTEGRITY}"
    after_canonical="$(jq --compact-output --sort-keys . "${after_path}")" || \
        recovery_fail "${DUIT_STAGE_DUMP}" integrity "${DUIT_EXIT_INTEGRITY}"
    [[ "${before_canonical}" == "${after_canonical}" ]] || \
        recovery_fail "${DUIT_STAGE_DUMP}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
}

verify_recovery_tool_versions() {
    local age_version jq_version azcopy_version
    require_command age
    require_command jq
    require_command azcopy
    require_command openssl

    age_version="$(age --version | sed 's/^v//')"
    jq_version="$(jq --version | sed -E 's/^jq-([0-9.]+).*/\1/')"
    azcopy_version="$(azcopy --version | awk '{print $3}')"

    [[ "${age_version}" == "${AGE_VERSION}" ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
    [[ "${jq_version}" == "${JQ_VERSION}" ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
    [[ "${azcopy_version}" == "${AZCOPY_VERSION}" ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
    verify_locked_executable age "${AGE_BINARY_SHA256}"
    verify_locked_executable jq "${JQ_BINARY_SHA256}"
    verify_locked_executable azcopy "${AZCOPY_BINARY_SHA256}"
    openssl version | grep -Eq '^OpenSSL 3\.' || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
}

canonicalize_json() {
    local input="$1"
    local output="$2"
    local temporary="${output}.partial.$$"
    jq --compact-output --sort-keys . "${input}" > "${temporary}" || {
        rm -f -- "${temporary}"
        recovery_fail "${DUIT_STAGE_MANIFEST}" integrity "${DUIT_EXIT_INTEGRITY}"
    }
    chmod 0600 -- "${temporary}"
    mv -- "${temporary}" "${output}"
}

assert_canonical_json() {
    local input="$1"
    local temporary
    temporary="$(mktemp "${TMPDIR:-/tmp}/duit-canonical.XXXXXX")"
    trap 'rm -f -- "${temporary}"' RETURN
    jq --compact-output --sort-keys . "${input}" > "${temporary}" || \
        recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" integrity "${DUIT_EXIT_INTEGRITY}"
    cmp -s -- "${input}" "${temporary}" || \
        recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" integrity "${DUIT_EXIT_INTEGRITY}"
    rm -f -- "${temporary}"
    trap - RETURN
}

assert_backup_id() {
    [[ "$1" =~ ^duit-pg-[0-9]{8}T[0-9]{6}Z-[0-9a-f]{16}$ ]] || \
        recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" integrity "${DUIT_EXIT_INTEGRITY}"
}

assert_object_name() {
    [[ "$1" =~ ^[a-z0-9][a-z0-9/_-]*/duit-pg-[0-9]{8}T[0-9]{6}Z-[0-9a-f]{16}/duit-pg-[0-9]{8}T[0-9]{6}Z-[0-9a-f]{16}[.](manifest[.]json|manifest[.]ed25519|dump[.]age|verification[.]json)$ ]] || \
        recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" integrity "${DUIT_EXIT_INTEGRITY}"
}

verify_artifact_set() {
    local generation_directory="$1"
    local marker_path="$2"
    local signing_public_key="$3"
    local role name expected_sha path common_prefix public_der signing_key_id expected_basename

    [[ -d "${generation_directory}" && ! -L "${generation_directory}" ]] || \
        recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" safety "${DUIT_EXIT_SAFETY}"
    require_regular_file "${marker_path}"
    require_regular_file "${signing_public_key}"
    assert_canonical_json "${marker_path}"

    jq --exit-status '
      .schema_version == 1 and
      .trust == "untrusted-completion-index-v1" and
      .upload_order == "last" and
      (.objects | length == 4) and
      ([.objects[].role] | sort == ["encrypted_archive","manifest_signature","signed_manifest","verification_report"])
    ' "${marker_path}" >/dev/null || \
        recovery_fail "${DUIT_STAGE_COMPLETION_MARKER}" integrity "${DUIT_EXIT_INTEGRITY}"

    VERIFIED_BACKUP_ID="$(jq -r '.backup_id' "${marker_path}")"
    assert_backup_id "${VERIFIED_BACKUP_ID}"
    common_prefix=
    for role in signed_manifest manifest_signature encrypted_archive verification_report; do
        name="$(jq -r --arg role "${role}" '.objects[] | select(.role == $role) | .name' "${marker_path}")"
        expected_sha="$(jq -r --arg role "${role}" '.objects[] | select(.role == $role) | .sha256' "${marker_path}")"
        assert_object_name "${name}"
        [[ "${expected_sha}" =~ ^[0-9a-f]{64}$ ]] || \
            recovery_fail "${DUIT_STAGE_COMPLETION_MARKER}" integrity "${DUIT_EXIT_INTEGRITY}"
        [[ "$(basename -- "$(dirname -- "${name}")")" == "${VERIFIED_BACKUP_ID}" ]] || \
            recovery_fail "${DUIT_STAGE_COMPLETION_MARKER}" integrity "${DUIT_EXIT_INTEGRITY}"
        case "${role}" in
            signed_manifest) expected_basename="${VERIFIED_BACKUP_ID}.manifest.json" ;;
            manifest_signature) expected_basename="${VERIFIED_BACKUP_ID}.manifest.ed25519" ;;
            encrypted_archive) expected_basename="${VERIFIED_BACKUP_ID}.dump.age" ;;
            verification_report) expected_basename="${VERIFIED_BACKUP_ID}.verification.json" ;;
        esac
        [[ "$(basename -- "${name}")" == "${expected_basename}" ]] || \
            recovery_fail "${DUIT_STAGE_COMPLETION_MARKER}" integrity "${DUIT_EXIT_INTEGRITY}"
        if [[ -z "${common_prefix}" ]]; then
            common_prefix="$(dirname -- "${name}")"
        else
            [[ "$(dirname -- "${name}")" == "${common_prefix}" ]] || \
                recovery_fail "${DUIT_STAGE_COMPLETION_MARKER}" integrity "${DUIT_EXIT_INTEGRITY}"
        fi
        path="${generation_directory}/$(basename -- "${name}")"
        [[ -f "${path}" && ! -L "${path}" ]] || \
            recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" integrity "${DUIT_EXIT_INTEGRITY}"
        [[ "$(sha256_file "${path}")" == "${expected_sha}" ]] || \
            recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" integrity "${DUIT_EXIT_INTEGRITY}"
        case "${role}" in
            signed_manifest) VERIFIED_MANIFEST_PATH="${path}" ;;
            manifest_signature) VERIFIED_SIGNATURE_PATH="${path}" ;;
            encrypted_archive) VERIFIED_ARCHIVE_PATH="${path}" ;;
            verification_report) VERIFIED_REPORT_PATH="${path}" ;;
        esac
    done

    assert_canonical_json "${VERIFIED_MANIFEST_PATH}"
    assert_canonical_json "${VERIFIED_REPORT_PATH}"
    jq --exit-status \
        --arg backup_id "${VERIFIED_BACKUP_ID}" \
        --arg canonical_json "${CANONICAL_JSON_ALGORITHM}" \
        --arg encryption "${ARCHIVE_ENCRYPTION_ALGORITHM}" \
        --arg signature "${MANIFEST_SIGNATURE_ALGORITHM}" \
        --arg checksum "${CHECKSUM_ALGORITHM}" \
        --arg age_binary_sha256 "${AGE_BINARY_SHA256}" \
        --arg legacy_versions "${DUIT_FLYWAY_LEGACY_VERSIONS}" \
        --arg v13_versions "${DUIT_FLYWAY_V13_VERSIONS}" \
        --arg v14_versions "${DUIT_FLYWAY_V14_VERSIONS}" \
        --arg v15_versions "${DUIT_FLYWAY_V15_VERSIONS}" \
        --arg v19_versions "${DUIT_FLYWAY_V19_VERSIONS}" \
        --arg v21_versions "${DUIT_FLYWAY_V21_VERSIONS}" \
        --arg v22_versions "${DUIT_FLYWAY_V22_VERSIONS}" \
        --arg v23_versions "${DUIT_FLYWAY_V23_VERSIONS}" \
        --arg v25_versions "${DUIT_FLYWAY_V25_VERSIONS}" \
        --arg v27_versions "${DUIT_FLYWAY_V27_VERSIONS}" \
        --arg v29_versions "${DUIT_FLYWAY_V29_VERSIONS}" \
        --arg current_versions "${DUIT_FLYWAY_CURRENT_VERSIONS}" \
        --argjson current_level "${DUIT_FLYWAY_CURRENT_LEVEL}" \
        --arg jq_binary_sha256 "${JQ_BINARY_SHA256}" '
      [.database.flyway_history[].version] as $versions |
      .schema_version == 1 and
      .backup_id == $backup_id and
      .algorithms.canonical_json == $canonical_json and
      .algorithms.archive_encryption == $encryption and
      .algorithms.manifest_signature == $signature and
      .algorithms.checksum == $checksum and
      .tools.age_version == "1.3.1" and
      .tools.age_binary_sha256 == $age_binary_sha256 and
      .tools.jq_version == "1.8.2" and
      .tools.jq_binary_sha256 == $jq_binary_sha256 and
      (.tools.openssl_version | startswith("OpenSSL 3.")) and
      (.tools.openssl_binary_sha256 | test("^[0-9a-f]{64}$")) and
      (.source.pg_dump_binary_sha256 | test("^[0-9a-f]{64}$")) and
      (.source.pg_restore_binary_sha256 | test("^[0-9a-f]{64}$")) and
      (.source.metadata_snapshot_sha256 | test("^[0-9a-f]{64}$")) and
      .source.metadata_stability == "verified-before-and-after-pg-dump" and
      (($versions == ($legacy_versions | split(",")) and .database.flyway_required_level == 11.2) or
       ($versions == ($v13_versions | split(",")) and .database.flyway_required_level == 13) or
       ($versions == ($v14_versions | split(",")) and .database.flyway_required_level == 14) or
       ($versions == ($v15_versions | split(",")) and .database.flyway_required_level == 15) or
       ($versions == ($v19_versions | split(",")) and .database.flyway_required_level == 19) or
       ($versions == ($v21_versions | split(",")) and .database.flyway_required_level == 21) or
       ($versions == ($v22_versions | split(",")) and .database.flyway_required_level == 22) or
       ($versions == ($v23_versions | split(",")) and .database.flyway_required_level == 23) or
       ($versions == ($v25_versions | split(",")) and .database.flyway_required_level == 25) or
       # Backups of V27 made before V29 existed were labelled 26 by mistake.
       ($versions == ($v27_versions | split(",")) and (.database.flyway_required_level == 27 or .database.flyway_required_level == 26)) or
       ($versions == ($v29_versions | split(",")) and .database.flyway_required_level == 29) or
       ($versions == ($current_versions | split(",")) and .database.flyway_required_level == $current_level)) and
      all(.database.flyway_history[]; .success == true) and
      (.database.required_extensions | has("pgcrypto") and has("timescaledb") and has("vector")) and
      (.archive.sha256 | test("^[0-9a-f]{64}$")) and
      (.archive.plaintext_sha256 | test("^[0-9a-f]{64}$"))
    ' "${VERIFIED_MANIFEST_PATH}" >/dev/null || \
        recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" compatibility "${DUIT_EXIT_COMPATIBILITY}"

    [[ "$(jq -r '.archive.object_file' "${VERIFIED_MANIFEST_PATH}")" == "$(basename -- "${VERIFIED_ARCHIVE_PATH}")" ]] || \
        recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" integrity "${DUIT_EXIT_INTEGRITY}"
    [[ "$(jq -r '.archive.sha256' "${VERIFIED_MANIFEST_PATH}")" == "$(sha256_file "${VERIFIED_ARCHIVE_PATH}")" ]] || \
        recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" integrity "${DUIT_EXIT_INTEGRITY}"
    grep -a -m1 -q '^-> X25519 ' "${VERIFIED_ARCHIVE_PATH}" || \
        recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" compatibility "${DUIT_EXIT_COMPATIBILITY}"

    public_der="$(mktemp "${TMPDIR:-/tmp}/duit-verify-public.XXXXXX")"
    openssl pkey -pubin -in "${signing_public_key}" -outform DER -out "${public_der}" >/dev/null 2>&1 || {
        rm -f -- "${public_der}"
        recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" authenticity "${DUIT_EXIT_AUTHENTICITY}"
    }
    signing_key_id="$(sha256_file "${public_der}")"
    rm -f -- "${public_der}"
    [[ "${signing_key_id}" == "$(jq -r '.key_ids.manifest_signing' "${VERIFIED_MANIFEST_PATH}")" ]] || \
        recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" authenticity "${DUIT_EXIT_AUTHENTICITY}"
    openssl pkeyutl -verify -rawin -pubin \
        -inkey "${signing_public_key}" \
        -sigfile "${VERIFIED_SIGNATURE_PATH}" \
        -in "${VERIFIED_MANIFEST_PATH}" >/dev/null 2>&1 || \
        recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" authenticity "${DUIT_EXIT_AUTHENTICITY}"

    jq --exit-status --arg backup_id "${VERIFIED_BACKUP_ID}" '
      .schema_version == 1 and
      .backup_id == $backup_id and
      .status == "passed" and
      .failure_category == "none"
    ' "${VERIFIED_REPORT_PATH}" >/dev/null || \
        recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" integrity "${DUIT_EXIT_INTEGRITY}"
    jq --exit-status --argjson manifest "$(cat "${VERIFIED_MANIFEST_PATH}")" '
      .checks.metadata_stability == "passed-before-and-after-pg-dump" and
      .runtime_tools.age_binary_sha256 == $manifest.tools.age_binary_sha256 and
      .runtime_tools.jq_binary_sha256 == $manifest.tools.jq_binary_sha256 and
      .runtime_tools.pg_dump_binary_sha256 == $manifest.source.pg_dump_binary_sha256 and
      .runtime_tools.pg_restore_binary_sha256 == $manifest.source.pg_restore_binary_sha256
    ' "${VERIFIED_REPORT_PATH}" >/dev/null || \
        recovery_fail "${DUIT_STAGE_ARTIFACT_VERIFICATION}" integrity "${DUIT_EXIT_INTEGRITY}"

    export VERIFIED_BACKUP_ID VERIFIED_MANIFEST_PATH VERIFIED_SIGNATURE_PATH VERIFIED_ARCHIVE_PATH VERIFIED_REPORT_PATH
}

postgres_exec() {
    local container="$1"
    local user="$2"
    local database="$3"
    local sql="$4"
    docker exec "${container}" psql \
        --username="${user}" \
        --dbname="${database}" \
        --no-password \
        --tuples-only \
        --no-align \
        --set=ON_ERROR_STOP=1 \
        --command="${sql}"
}

write_prometheus_metric_file() {
    local target="$1"
    local content_file="$2"
    local target_parent temporary
    target_parent="$(dirname -- "${target}")"
    ensure_private_directory "${target_parent}"
    temporary="${target}.partial.$$"
    cp -- "${content_file}" "${temporary}"
    chmod 0640 -- "${temporary}"
    mv -- "${temporary}" "${target}"
}

merge_prometheus_metric_file() {
    local target="$1"
    local updates="$2"
    local target_parent temporary existing
    target_parent="$(dirname -- "${target}")"
    ensure_private_directory "${target_parent}"
    temporary="${target}.partial.$$"
    existing="${target}.existing.$$"
    if [[ -e "${target}" ]]; then
        [[ -f "${target}" && ! -L "${target}" ]] || \
            recovery_fail "${DUIT_STAGE_PREFLIGHT}" safety "${DUIT_EXIT_SAFETY}"
        cp -- "${target}" "${existing}"
    else
        : > "${existing}"
    fi
    awk '
      FNR == NR { replacement[$1] = $0; order[++count] = $1; next }
      !($1 in replacement) { print }
      END { for (item = 1; item <= count; item++) print replacement[order[item]] }
    ' "${updates}" "${existing}" > "${temporary}"
    chmod 0640 -- "${temporary}"
    mv -- "${temporary}" "${target}"
    rm -f -- "${existing}"
}
