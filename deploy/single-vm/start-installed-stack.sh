#!/usr/bin/env bash
set -euo pipefail

: "${DUIT_API_RELEASE_DIR:?}" "${DUIT_IMAGE_OVERRIDE:?}" "${DUIT_TOOL_DIR:?}"
: "${DUIT_FRONTEND_ROOT:?}" "${PRODUCTION_ENV_FILE:?}" "${COMPOSE_PROJECT_NAME:?}"
export PRODUCTION_ENV_FILE DUIT_FRONTEND_ROOT
cd "$DUIT_API_RELEASE_DIR"
compose=(docker compose -p "$COMPOSE_PROJECT_NAME" --env-file "$PRODUCTION_ENV_FILE"
  -f docker-compose.prod.yml -f "$DUIT_IMAGE_OVERRIDE"
  -f "$DUIT_TOOL_DIR/caddy.compose.yml" --profile edge)
"${compose[@]}" config --quiet
"${compose[@]}" start --wait --wait-timeout 150 postgres redis
"${compose[@]}" start --wait --wait-timeout 180 api caddy
