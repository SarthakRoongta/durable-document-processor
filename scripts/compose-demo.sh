#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

project="document-recovery-$(date +%s)-$$"
export API_PORT="${API_PORT:-18080}"
export FIRST_ATTEMPT_DELAY=45s WORKER_LEASE=8s

cleanup() {
    status=$?
    if (( status != 0 )); then
        docker compose --project-name "$project" logs --tail 100 >&2 || true
    fi
    docker compose --project-name "$project" down --volumes || true
    exit "$status"
}
trap cleanup EXIT

docker compose --project-name "$project" up -d --build
python3 scripts/recovery_demo.py compose \
    --project "$project" \
    --base-url "http://127.0.0.1:$API_PORT" \
    --report recovery-results/compose.json
