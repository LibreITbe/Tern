#!/usr/bin/env bash
# Start a throwaway Stalwart (Podman or Docker), seed it, run the integration
# tests, and tear it down again. Usage: scripts/integration.sh [--keep]
#   --keep  leave the container running afterwards (stop: podman-compose -f tests/docker-compose.yml down)
set -euo pipefail

cd "$(dirname "$0")/.."
[ -f "$HOME/.cargo/env" ] && source "$HOME/.cargo/env"

if command -v podman-compose >/dev/null; then
  compose=(podman-compose -f "$PWD/tests/docker-compose.yml")
elif docker compose version >/dev/null 2>&1; then
  compose=(docker compose -f "$PWD/tests/docker-compose.yml")
else
  echo "need podman-compose or docker compose" >&2
  exit 1
fi

keep=false
[[ "${1:-}" == "--keep" ]] && keep=true

"${compose[@]}" down >/dev/null 2>&1 || true
"${compose[@]}" up -d >/dev/null
$keep || trap '"${compose[@]}" down >/dev/null 2>&1' EXIT

export TERN_STALWART_URL="http://127.0.0.1:18080"
seed_out=$(tests/seed.sh)
export BOB_APP_PASSWORD="${seed_out#BOB_APP_PASSWORD=}"

# One test at a time: Stalwart allows 4 concurrent requests per account, and
# separate test functions use separate clients that can't share one limiter.
cargo test -p tern-integration-tests -- --ignored --test-threads=1
