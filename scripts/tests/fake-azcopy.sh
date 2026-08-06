#!/usr/bin/env bash
set -Eeuo pipefail

[[ "${1:-}" == copy && -n "${2:-}" && -n "${3:-}" ]] || exit 2
source_path="$2"
destination_path="$3"

remote_path() {
    local url="$1"
    local without_scheme="${url#https://}"
    local object_path="${without_scheme#*/}"
    [[ "${url}" == https://* && "${object_path}" != "${without_scheme}" ]] || exit 2
    printf '%s/%s\n' "${FAKE_AZCOPY_ROOT}" "${object_path}"
}

matches_once() {
    local mode="$1"
    local pattern="$2"
    local name="$3"
    local state
    state="${FAKE_AZCOPY_ROOT}/.${mode}-$(printf '%s' "${name}" | tr '/.' '__')"
    [[ -n "${pattern}" && "${name}" == *"${pattern}"* && ! -e "${state}" ]] || return 1
    : > "${state}"
}

if [[ "${source_path}" == https://* ]]; then
    remote_source="$(remote_path "${source_path}")"
    [[ -f "${remote_source}" ]] || exit 1
    [[ ! -e "${destination_path}" ]] || exit 1
    cp -- "${remote_source}" "${destination_path}"
    exit 0
fi

remote_destination="$(remote_path "${destination_path}")"
object_name="${destination_path#https://*/}"
if matches_once before "${FAKE_AZCOPY_FAIL_BEFORE_WRITE_ONCE_PATTERN:-}" "${object_name}"; then
    exit 1
fi
[[ ! -e "${remote_destination}" ]] || exit 1
mkdir -p -- "$(dirname -- "${remote_destination}")"
cp -- "${source_path}" "${remote_destination}"
if matches_once after "${FAKE_AZCOPY_FAIL_AFTER_WRITE_ONCE_PATTERN:-}" "${object_name}"; then
    exit 1
fi
