#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(CDPATH= cd -- "${SCRIPT_DIR}/.." && pwd)"
ENV_FILE="${ENV_FILE:-${PROJECT_DIR}/.env.production}"
BACKUP_DIR="${BACKUP_DIR:-${PROJECT_DIR}/backups}"
COMPOSE_FILE="${PROJECT_DIR}/docker-compose.prod.yml"
TIMESTAMP="$(date -u +'%Y%m%dT%H%M%SZ')"
BACKUP_FILE="${BACKUP_DIR}/duit-${TIMESTAMP}.dump"

[[ -f "${ENV_FILE}" ]] || {
    printf 'ERROR: Missing %s\n' "${ENV_FILE}" >&2
    exit 1
}

mkdir -p "${BACKUP_DIR}"
TEMP_FILE="$(mktemp "${BACKUP_DIR}/.duit-backup.XXXXXX")"
trap 'rm -f "${TEMP_FILE}"' EXIT

cd "${PROJECT_DIR}"

printf 'Creating compressed PostgreSQL backup...\n'
docker compose --env-file "${ENV_FILE}" -f "${COMPOSE_FILE}" exec -T postgres \
    sh -c 'exec pg_dump --username="$POSTGRES_USER" --dbname="$POSTGRES_DB" --format=custom --compress=9' \
    > "${TEMP_FILE}"

[[ -s "${TEMP_FILE}" ]] || {
    printf 'ERROR: pg_dump produced an empty backup.\n' >&2
    exit 1
}

chmod 0600 "${TEMP_FILE}"
mv "${TEMP_FILE}" "${BACKUP_FILE}"
trap - EXIT

printf 'Backup created: %s\n' "${BACKUP_FILE}"
