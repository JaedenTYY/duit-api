#!/usr/bin/env bash
set -Eeuo pipefail

[[ -n "${RESTORE_SMOKE_SENTINEL:-}" ]] || exit 10
: > "${RESTORE_SMOKE_SENTINEL}"
exit 99
