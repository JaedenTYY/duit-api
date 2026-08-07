#!/usr/bin/env bash
set -Eeuo pipefail

required=(
    RESTORE_DRILL_API_IMAGE
    RESTORE_DRILL_NETWORK
    RESTORE_DRILL_REDIS_CONTAINER
    RESTORE_DRILL_RUN_ID
    RESTORED_DATABASE_CONTAINER
    RESTORED_DATABASE_NAME
    RESTORE_TARGET_USER
    RESTORE_DATABASE_PASSWORD
    RESTORE_DRILL_JWT_SECRET
    RESTORE_DRILL_REFRESH_SECRET
    RESTORE_DRILL_RETRY_KEY
)
for variable in "${required[@]}"; do
    [[ -n "${!variable:-}" ]] || exit 10
done

api_container="duit-restore-smoke-api-${RESTORE_DRILL_RUN_ID}"
[[ "${api_container}" =~ ^duit-restore-smoke-api-[a-z0-9-]+$ ]] || exit 12
docker inspect "${api_container}" >/dev/null 2>&1 && exit 12

cleanup() {
    docker rm --force "${api_container}" >/dev/null 2>&1 || true
}
trap cleanup EXIT

docker run --detach \
    --name "${api_container}" \
    --network "${RESTORE_DRILL_NETWORK}" \
    --env SPRING_PROFILES_ACTIVE=prod \
    --env SPRING_FLYWAY_ENABLED=false \
    --env "DATABASE_URL=r2dbc:postgresql://${RESTORED_DATABASE_CONTAINER}:5432/${RESTORED_DATABASE_NAME}" \
    --env "JDBC_DATABASE_URL=jdbc:postgresql://${RESTORED_DATABASE_CONTAINER}:5432/${RESTORED_DATABASE_NAME}" \
    --env "DATABASE_USER=${RESTORE_TARGET_USER}" \
    --env "DATABASE_PASSWORD=${RESTORE_DATABASE_PASSWORD}" \
    --env "REDIS_HOST=${RESTORE_DRILL_REDIS_CONTAINER}" \
    --env REDIS_PORT=6379 \
    --env "JWT_SECRET=${RESTORE_DRILL_JWT_SECRET}" \
    --env JWT_EXPIRY=900 \
    --env JWT_ISSUER=https://restore-drill.example.test \
    --env JWT_AUDIENCE=duit-restore-drill \
    --env "REFRESH_SESSION_KEY_SECRET=${RESTORE_DRILL_REFRESH_SECRET}" \
    --env "REFRESH_RETRY_ENCRYPTION_KEY=${RESTORE_DRILL_RETRY_KEY}" \
    --env REFRESH_COOKIE_NAME=__Host-duit-refresh \
    --env REFRESH_COOKIE_SECURE=true \
    --env REFRESH_COOKIE_SAME_SITE=None \
    --env RATE_LIMIT_ENABLED=false \
    --env CORS_ALLOWED_ORIGINS=https://restore-drill.example.test \
    --env OCR_PROVIDER=mock \
    --env AI_PROVIDER=mock \
    --env APP_MOCK_AI=true \
    --env STATEMENT_PROVIDER=mock \
    --env GMAIL_PROVIDER=mock \
    "${RESTORE_DRILL_API_IMAGE}" >/dev/null

for attempt in {1..90}; do
    if docker exec "${api_container}" curl --fail --silent \
        http://127.0.0.1:8080/actuator/health >/dev/null 2>&1; then
        break
    fi
    [[ "${attempt}" -lt 90 ]] || exit 43
    sleep 2
done

unauthenticated_status="$(docker exec "${api_container}" curl --silent \
    --output /dev/null --write-out '%{http_code}' http://127.0.0.1:8080/transactions)"
[[ "${unauthenticated_status}" == 401 ]] || exit 43

printf '{"schema_version":1,"stage":"application_smoke","status":"passed","category":"none","exit_code":0}\n'
