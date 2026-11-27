#!/usr/bin/env bash
# Start the local test Stalwart with lots of demo data, for trying Tern by hand.
# Data lives in a tmpfs: stopping the container throws it away.
#   stop: podman-compose -f tests/docker-compose.yml down
set -euo pipefail
cd "$(dirname "$0")/.."
if command -v podman-compose >/dev/null; then
  compose=(podman-compose -f "$PWD/tests/docker-compose.yml")
else
  compose=(docker compose -f "$PWD/tests/docker-compose.yml")
fi
"${compose[@]}" down >/dev/null 2>&1 || true
"${compose[@]}" up -d >/dev/null
export TERN_STALWART_URL="http://127.0.0.1:18080"
seed_out=$(tests/seed.sh)
export BOB_APP_PASSWORD="${seed_out#BOB_APP_PASSWORD=}"
python3 -I tests/seed_demo.py
python3 -I tests/seed_showcase.py
cat <<INFO
Server:  http://127.0.0.1:18080
alice@tern.test / alice-test-pw
bob@tern.test   / bob-test-pw (TOTP JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP), app password $BOB_APP_PASSWORD
alice.home@jansen.test / alice-home-pw   (Alice's second, personal account)
support@tern.test      / support-test-pw (team mailbox, Inbox shared with alice and bob)
INFO
