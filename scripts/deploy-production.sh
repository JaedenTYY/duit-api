#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(CDPATH= cd -- "${SCRIPT_DIR}/.." && pwd)"
ENV_FILE="${ENV_FILE:-${PROJECT_DIR}/.env.production}"
COMPOSE_FILE="${PROJECT_DIR}/docker-compose.prod.yml"
HEALTH_URL="${HEALTH_URL:-http://127.0.0.1:8080/actuator/health}"
HEALTH_ATTEMPTS="${HEALTH_ATTEMPTS:-36}"

read_env_value() {
    local key="$1"
    awk -F= -v key="${key}" '
        $0 !~ /^[[:space:]]*#/ && $1 == key {
            sub(/^[^=]*=/, "")
            gsub(/^[[:space:]]+|[[:space:]]+$/, "")
            gsub(/^"|"$/, "")
            print
            exit
        }
    ' "${ENV_FILE}"
}

fail() {
    printf 'ERROR: %s\n' "$*" >&2
    exit 1
}

require_real_value() {
    local key="$1"
    local value
    value="$(read_env_value "${key}")"
    [[ -n "${value}" ]] || fail "${key} must be set in ${ENV_FILE}."
    [[ "${value}" != replace-with-* ]] || fail "${key} still contains an example placeholder."
}

# Refuse to build an unintended checkout or tracked/untracked build inputs.
release_sha="${DUIT_API_RELEASE_SHA:-}"
[[ "${release_sha}" =~ ^[0-9a-f]{40}$ ]] || fail "Set DUIT_API_RELEASE_SHA to the verified 40-character release commit."
[[ "$(git -C "${PROJECT_DIR}" rev-parse --verify HEAD)" == "${release_sha}" ]] \
    || fail "The current checkout does not match DUIT_API_RELEASE_SHA."
release_status="$(git -C "${PROJECT_DIR}" status --porcelain --untracked-files=normal)" \
    || fail "Unable to verify the release checkout status."
[[ -z "${release_status}" ]] || fail "The release checkout must be clean."
printf 'Duit API release commit: %s\n' "${release_sha}"

[[ -f "${ENV_FILE}" ]] || fail "Missing ${ENV_FILE}; copy .env.production.example and set production values."
ENV_FILE="$(cd -- "$(dirname -- "${ENV_FILE}")" && pwd)/$(basename -- "${ENV_FILE}")"
# Compose interpolation and the service env_file must read the same file.
export PRODUCTION_ENV_FILE="${ENV_FILE}"

require_real_value DATABASE_PASSWORD
require_real_value JWT_SECRET
require_real_value JWT_ISSUER
require_real_value JWT_AUDIENCE
require_real_value REFRESH_SESSION_KEY_SECRET
require_real_value REFRESH_RETRY_ENCRYPTION_KEY
require_real_value CORS_ALLOWED_ORIGINS

refresh_session_secret="${REFRESH_SESSION_KEY_SECRET:-$(read_env_value REFRESH_SESSION_KEY_SECRET)}"
[[ ${#refresh_session_secret} -ge 32 ]] \
    || fail "REFRESH_SESSION_KEY_SECRET must contain at least 32 characters"
refresh_retry_key="${REFRESH_RETRY_ENCRYPTION_KEY:-$(read_env_value REFRESH_RETRY_ENCRYPTION_KEY)}"
refresh_retry_bytes="$(
    printf '%s' "${refresh_retry_key}" |
        openssl base64 -d -A 2>/dev/null |
        wc -c |
        tr -d '[:space:]'
)" || fail "REFRESH_RETRY_ENCRYPTION_KEY must be valid base64"
[[ "${refresh_retry_bytes}" == "32" ]] \
    || fail "REFRESH_RETRY_ENCRYPTION_KEY must decode to exactly 32 bytes"

rate_limit_enabled="${RATE_LIMIT_ENABLED:-$(read_env_value RATE_LIMIT_ENABLED)}"
rate_limit_enabled="${rate_limit_enabled:-true}"
rate_limit_secret="${RATE_LIMIT_KEY_SECRET:-$(read_env_value RATE_LIMIT_KEY_SECRET)}"
if [[ "${rate_limit_enabled}" == "true" ]]; then
  require_real_value RATE_LIMIT_KEY_SECRET
  if [[ ${#rate_limit_secret} -lt 32 ]]; then
    fail "RATE_LIMIT_KEY_SECRET must contain at least 32 characters when rate limiting is enabled"
  fi
fi

cd "${PROJECT_DIR}"

compose_args=(--env-file "${ENV_FILE}" -f "${COMPOSE_FILE}")
ocr_provider="${OCR_PROVIDER:-$(read_env_value OCR_PROVIDER)}"
api_domain="${API_DOMAIN:-$(read_env_value API_DOMAIN)}"
acme_email="${ACME_EMAIL:-$(read_env_value ACME_EMAIL)}"

if [[ "${ocr_provider}" == "google-vision" ]]; then
    [[ -f "${PROJECT_DIR}/secrets/google-service-account.json" ]] \
        || fail "Missing secrets/google-service-account.json for Google Vision OCR."
fi

if [[ "${ocr_provider}" == "sidecar" ]]; then
    compose_args+=(--profile ocr)
fi

if [[ -n "${api_domain}" ]]; then
    [[ -n "${acme_email}" ]] || fail "ACME_EMAIL is required when API_DOMAIN is configured."
    compose_args+=(--profile edge)
fi

printf 'Validating production Compose configuration...\n'
docker compose "${compose_args[@]}" config --quiet

printf 'Pulling third-party images...\n'
docker compose "${compose_args[@]}" pull postgres redis
if [[ -n "${api_domain}" ]]; then
    docker compose "${compose_args[@]}" pull caddy
fi

printf 'Building the API image...\n'
docker compose "${compose_args[@]}" build --pull api
if [[ "${ocr_provider}" == "sidecar" ]]; then
    docker compose "${compose_args[@]}" build --pull ocr
fi

printf 'Starting production services...\n'
services=(postgres redis)
if [[ "${ocr_provider}" == "sidecar" ]]; then
    services+=(ocr)
fi
services+=(api)
if [[ -n "${api_domain}" ]]; then
    services+=(caddy)
else
    printf 'API_DOMAIN is blank; Caddy is intentionally not started. Use the loopback health URL or an SSH tunnel.\n'
fi
docker compose "${compose_args[@]}" up --detach "${services[@]}"

docker compose "${compose_args[@]}" ps

printf 'Waiting for API health...\n'
for ((attempt = 1; attempt <= HEALTH_ATTEMPTS; attempt++)); do
    if health_response="$(curl --fail --silent --show-error --max-time 5 "${HEALTH_URL}" 2>/dev/null)" \
        && [[ "${health_response}" == *'"status":"UP"'* ]]; then
        printf 'Production API is healthy.\n'
        exit 0
    fi
    sleep 5
done

docker compose "${compose_args[@]}" ps >&2
fail "API did not become healthy after $((HEALTH_ATTEMPTS * 5)) seconds."
