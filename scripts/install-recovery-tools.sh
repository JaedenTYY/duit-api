#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(CDPATH='' cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib/backup-common.sh
source "${SCRIPT_DIR}/lib/backup-common.sh"
load_recovery_tool_lock "${SCRIPT_DIR}"

destination="${1:-${SCRIPT_DIR}/../build/recovery-tools}"
archive_root=

cleanup() {
    if [[ -n "${archive_root}" && -d "${archive_root}" && ! -L "${archive_root}" ]]; then
        rm -rf -- "${archive_root:?}"
    fi
}
trap cleanup EXIT

[[ "$(uname -s)" == Linux && "$(uname -m)" == x86_64 ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
require_command curl
require_command tar

ensure_private_directory "${destination}"
ensure_private_directory "${destination}/bin"
archive_root="$(mktemp -d "${TMPDIR:-/tmp}/duit-recovery-tools.XXXXXX")"
chmod 0700 "${archive_root}"

download_checked() {
    local url="$1"
    local expected_sha256="$2"
    local output="$3"
    curl --fail --location --silent --show-error --retry 3 --output "${output}" "${url}" || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" infrastructure "${DUIT_EXIT_INFRASTRUCTURE}"
    [[ "$(sha256_file "${output}")" == "${expected_sha256}" ]] || \
        recovery_fail "${DUIT_STAGE_PREFLIGHT}" authenticity "${DUIT_EXIT_AUTHENTICITY}"
}

download_checked "${AGE_URL}" "${AGE_SHA256}" "${archive_root}/age.tar.gz"
tar -xzf "${archive_root}/age.tar.gz" -C "${archive_root}"
install -m 0755 "${archive_root}/age/age" "${destination}/bin/age"
install -m 0755 "${archive_root}/age/age-keygen" "${destination}/bin/age-keygen"
install -m 0755 "${archive_root}/age/age-inspect" "${destination}/bin/age-inspect"

download_checked "${JQ_URL}" "${JQ_SHA256}" "${archive_root}/jq"
install -m 0755 "${archive_root}/jq" "${destination}/bin/jq"

download_checked "${AZCOPY_URL}" "${AZCOPY_SHA256}" "${archive_root}/azcopy.tar.gz"
tar -xzf "${archive_root}/azcopy.tar.gz" -C "${archive_root}"
install -m 0755 \
    "${archive_root}/azcopy_linux_amd64_${AZCOPY_VERSION}/azcopy" \
    "${destination}/bin/azcopy"

download_checked "${SHELLCHECK_URL}" "${SHELLCHECK_SHA256}" "${archive_root}/shellcheck.tar.gz"
tar -xzf "${archive_root}/shellcheck.tar.gz" -C "${archive_root}"
install -m 0755 \
    "${archive_root}/shellcheck-v${SHELLCHECK_VERSION}/shellcheck" \
    "${destination}/bin/shellcheck"

PATH="${destination}/bin:${PATH}"
export PATH
verify_recovery_tool_versions
[[ "$(shellcheck --version | awk '/^version:/ {print $2}')" == "${SHELLCHECK_VERSION}" ]] || \
    recovery_fail "${DUIT_STAGE_PREFLIGHT}" compatibility "${DUIT_EXIT_COMPATIBILITY}"
verify_locked_executable age-keygen "${AGE_KEYGEN_BINARY_SHA256}"
verify_locked_executable age-inspect "${AGE_INSPECT_BINARY_SHA256}"
verify_locked_executable shellcheck "${SHELLCHECK_BINARY_SHA256}"

{
    for tool in age age-keygen age-inspect jq azcopy shellcheck; do
        printf '%s  %s\n' "$(sha256_file "${destination}/bin/${tool}")" "${tool}"
    done
} > "${destination}/installed-binary-sha256.txt.partial"
chmod 0600 "${destination}/installed-binary-sha256.txt.partial"
mv -- "${destination}/installed-binary-sha256.txt.partial" "${destination}/installed-binary-sha256.txt"

recovery_event "${DUIT_STAGE_COMPLETE}" passed none 0
