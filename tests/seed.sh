#!/usr/bin/env bash
# Seed the test Stalwart (see docker-compose.yml) with:
#   alice@tern.test / alice-test-pw   plain account with sample mail (see seed_mail.py)
#   bob@tern.test   / bob-test-pw     TOTP 2FA enabled (secret JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP)
#                                     plus an app password, printed as BOB_APP_PASSWORD=...
# Uses Stalwart's management JMAP API (urn:stalwart:jmap), verified against v1.2.
set -euo pipefail

BASE="${TERN_STALWART_URL:-http://127.0.0.1:18080}"
ADMIN="admin:tern-admin-pw"

jmap() {
  curl -sf -m 10 -u "$ADMIN" -H 'content-type: application/json' "$BASE/jmap/" -d "$1"
}

# Wait until the server answers.
for _ in $(seq 60); do
  curl -s -o /dev/null -m 2 "$BASE/.well-known/jmap" && break
  sleep 1
done

created=$(jmap '{
  "using": ["urn:ietf:params:jmap:core", "urn:stalwart:jmap"],
  "methodCalls": [
    ["x:Domain/set", {"create": {"d": {"name": "tern.test"}}}, "0"],
    ["x:Account/set", {"create": {
      "alice": {"@type": "User", "name": "alice", "domainId": "#d",
        "credentials": {"0": {"@type": "Password", "secret": "alice-test-pw"}},
        "roles": {"@type": "User"}, "permissions": {"@type": "Inherit"}},
      "bob": {"@type": "User", "name": "bob", "domainId": "#d",
        "credentials": {"0": {"@type": "Password", "secret": "bob-test-pw",
          "otpUrl": "otpauth://totp/Tern:bob@tern.test?secret=JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP&issuer=Tern"}},
        "roles": {"@type": "User"}, "permissions": {"@type": "Inherit"}}
    }}, "1"]
  ]}')

bob_id=$(python3 -c 'import json,sys; r=json.load(sys.stdin)["methodResponses"][1][1]; print(r["created"]["bob"]["id"])' <<<"$created") || {
  echo "seeding accounts failed: $created" >&2
  exit 1
}

app=$(jmap '{
  "using": ["urn:ietf:params:jmap:core", "urn:stalwart:jmap"],
  "methodCalls": [["x:AppPassword/set",
    {"accountId": "'"$bob_id"'", "create": {"p": {"description": "tern-tests"}}}, "0"]]}')

# Sample mail for alice (folders, plain/HTML/attachment messages, a thread).
python3 -I "$(dirname "$0")/seed_mail.py"

python3 -c 'import json,sys; print("BOB_APP_PASSWORD=" + json.load(sys.stdin)["methodResponses"][0][1]["created"]["p"]["secret"])' <<<"$app" || {
  echo "creating app password failed: $app" >&2
  exit 1
}
