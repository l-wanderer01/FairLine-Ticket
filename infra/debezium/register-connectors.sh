#!/usr/bin/env bash
set -euo pipefail

CONNECT_URL="${KAFKA_CONNECT_URL:-http://localhost:8083}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

# 직접 관리하는 신뢰할 수 있는 .env를 shell 환경변수로 로딩
set -a
source "$REPO_ROOT/.env"
set +a

# 누락된 필수 값 검사
: "${DB_USER:?DB_USER가 필요합니다}"
: "${DB_PASSWORD:?DB_PASSWORD가 필요합니다}"
: "${CDC_DB_HOST:?CDC_DB_HOST가 필요합니다}"
: "${CDC_DB_PORT:?CDC_DB_PORT가 필요합니다}"
: "${CDC_DB_NAME:?CDC_DB_NAME이 필요합니다}"

render_connector() {
  jq '
    .config["database.hostname"] = env.CDC_DB_HOST |
    .config["database.port"] = env.CDC_DB_PORT |
    .config["database.user"] = env.DB_USER |
    .config["database.password"] = env.DB_PASSWORD |
    .config["database.dbname"] = env.CDC_DB_NAME
  ' "$1"
}

wait_for_connect() {
  echo "Waiting for Kafka Connect at $CONNECT_URL ..."
  until curl -sf "$CONNECT_URL/connectors" > /dev/null 2>&1; do
    sleep 3
  done
  echo "Kafka Connect is ready."
}

register_connector() {
  local name="$1"
  local file="$2"
  local existing

  existing=$(curl -sf "$CONNECT_URL/connectors/$name" 2>/dev/null || true)

  if [ -n "$existing" ]; then
    echo "Connector '$name' already exists, updating config..."

    render_connector "$file" |
      jq '.config' |
      curl -fsS -X PUT "$CONNECT_URL/connectors/$name/config" \
        -H "Content-Type: application/json" \
        --data-binary @- \
        --output /dev/null
  else
    echo "Registering connector '$name'..."

    render_connector "$file" |
      curl -fsS -X POST "$CONNECT_URL/connectors" \
        -H "Content-Type: application/json" \
        --data-binary @- \
        --output /dev/null
  fi

  echo ""
}

wait_for_connect
register_connector "payment-outbox-connector"   "$SCRIPT_DIR/payment-outbox-connector.json"
register_connector "ticketing-outbox-connector" "$SCRIPT_DIR/ticketing-outbox-connector.json"

echo "All connectors registered."
curl -s "$CONNECT_URL/connectors" | jq .
