#!/usr/bin/env bash

# Idempotent Azure object convergence primitives. The caller must source
# backup-common.sh, set AZCOPY_EXECUTABLE/AZURE_BACKUP_CONTAINER_URL/work_root,
# and hold the global recovery lock.

AZURE_OBJECTS_CREATED=0
AZURE_OBJECTS_REUSED=0
AZURE_AMBIGUOUS_WRITES_RECOVERED=0
work_root="${work_root:-}"

azcopy_bounded() {
    local attempt
    for ((attempt = 1; attempt <= AZURE_UPLOAD_RETRY_COUNT; attempt++)); do
        if "${AZCOPY_EXECUTABLE}" "$@" --log-level=ERROR --output-type=json \
            > "${work_root}/azcopy-command.json" 2>/dev/null; then
            return 0
        fi
        ((attempt < AZURE_UPLOAD_RETRY_COUNT)) && sleep "$((attempt * 2))"
    done
    return 1
}

remote_url_for() {
    printf '%s/%s\n' "${AZURE_BACKUP_CONTAINER_URL}" "$1"
}

read_remote_object() {
    local object_name="$1"
    local destination="$2"
    [[ "${DUIT_RECOVERY_LOCK_OWNED}" -eq 1 ]] || \
        recovery_fail "${DUIT_STAGE_LOCK}" safety "${DUIT_EXIT_SAFETY}"
    if [[ -e "${destination}" || -L "${destination}" ]]; then
        safe_remove_owned_regular "${work_root}" "${destination}"
    fi
    azcopy_bounded copy "$(remote_url_for "${object_name}")" "${destination}" \
        --from-to=BlobLocal --overwrite=false --check-length=true
}

ensure_remote_object() {
    local local_path="$1"
    local object_name="$2"
    local expected_sha256="$3"
    local read_back_path="$4"
    local upload_succeeded=0

    [[ "$(sha256_file "${local_path}")" == "${expected_sha256}" ]] || \
        recovery_fail "${DUIT_STAGE_UPLOAD}" integrity "${DUIT_EXIT_INTEGRITY}"

    if read_remote_object "${object_name}" "${read_back_path}"; then
        if [[ "$(sha256_file "${read_back_path}")" == "${expected_sha256}" ]]; then
            AZURE_OBJECTS_REUSED=$((AZURE_OBJECTS_REUSED + 1))
            safe_remove_owned_regular "${work_root}" "${read_back_path}"
            return 0
        fi
        safe_remove_owned_regular "${work_root}" "${read_back_path}"
        recovery_fail "${DUIT_STAGE_UPLOAD}" safety "${DUIT_EXIT_SAFETY}"
    fi

    if azcopy_bounded copy "${local_path}" "$(remote_url_for "${object_name}")" \
        --from-to=LocalBlob --overwrite=false --check-length=true --put-md5; then
        upload_succeeded=1
    fi

    # A client error may occur after Azure committed the object. Always read
    # back before classifying the result; never delete based on a client error.
    if read_remote_object "${object_name}" "${read_back_path}"; then
        if [[ "$(sha256_file "${read_back_path}")" != "${expected_sha256}" ]]; then
            safe_remove_owned_regular "${work_root}" "${read_back_path}"
            recovery_fail "${DUIT_STAGE_READ_BACK}" safety "${DUIT_EXIT_SAFETY}"
        fi
        safe_remove_owned_regular "${work_root}" "${read_back_path}"
        if [[ "${upload_succeeded}" -eq 1 ]]; then
            AZURE_OBJECTS_CREATED=$((AZURE_OBJECTS_CREATED + 1))
        else
            AZURE_AMBIGUOUS_WRITES_RECOVERED=$((AZURE_AMBIGUOUS_WRITES_RECOVERED + 1))
        fi
        return 0
    fi

    recovery_fail "${DUIT_STAGE_READ_BACK}" storage "${DUIT_EXIT_UPLOAD}"
}
