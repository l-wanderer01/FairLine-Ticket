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
# DB 계정과 비밀번호는 여기서 다루지 않는다. 커넥터 설정에는 ${env:...} 참조만 저장되고,
# 실제 값은 kafka-connect 컨테이너의 CDC_DB_USER, CDC_DB_PASSWORD에서 읽는다.
: "${CDC_DB_HOST:?CDC_DB_HOST가 필요합니다}"
: "${CDC_DB_PORT:?CDC_DB_PORT가 필요합니다}"
: "${CDC_DB_NAME:?CDC_DB_NAME이 필요합니다}"

render_connector() {
  jq '
    .config["database.hostname"] = env.CDC_DB_HOST |
    .config["database.port"] = env.CDC_DB_PORT |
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

# 실행 중인 커넥터를 건드리기 전에 새 설정(DB 접속 포함)을 검증한다.
validate_config() {
  local name="$1" config="$2"
  local class result

  class=$(jq -r '."connector.class"' <<< "$config")
  result=$(curl -fsS -X PUT "$CONNECT_URL/connector-plugins/$class/config/validate" \
    -H "Content-Type: application/json" \
    --data-binary @- <<< "$(jq --arg name "$name" '. + {name: $name}' <<< "$config")")

  if [ "$(jq '.error_count' <<< "$result")" != "0" ]; then
    echo "커넥터 설정 검증에 실패했습니다:" >&2
    jq -r '.configs[].value | select(.errors | length > 0) | "  \(.name): \(.errors | join("; "))"' <<< "$result" >&2
    return 1
  fi
}

connector_state() {
  curl -fsS "$CONNECT_URL/connectors/$1/status" |
    jq -r '"\(.connector.state) \(.tasks | length)"'
}

# Debezium은 오프셋을 topic.prefix 기준으로 저장한다. prefix만 바꾸면 기존 오프셋을 찾지 못해
# 초기 스냅샷으로 outbox에 남은 행을 모두 다시 발행하므로, 오프셋을 새 prefix로 옮긴다.
migrate_offsets() {
  local name="$1" old_prefix="$2" new_prefix="$3"
  local offsets

  echo "topic.prefix 변경: '$old_prefix' -> '$new_prefix'. 커넥터를 멈추고 오프셋을 옮깁니다..."
  curl -fsS -X PUT "$CONNECT_URL/connectors/$name/stop"

  for _ in $(seq 1 60); do
    [ "$(connector_state "$name")" = "STOPPED 0" ] && break
    sleep 1
  done
  if [ "$(connector_state "$name")" != "STOPPED 0" ]; then
    echo "커넥터 '$name'이 60초 안에 멈추지 않았습니다. 스크립트를 다시 실행하세요." >&2
    return 1
  fi

  offsets=$(curl -fsS "$CONNECT_URL/connectors/$name/offsets" |
    jq --arg old "$old_prefix" --arg new "$new_prefix" '
      [.offsets[] | select(.partition.server == $old and .offset != null)] |
      {offsets: (map({partition: {server: $new}, offset}) + map({partition, offset: null}))}')

  if [ "$(jq '.offsets | length' <<< "$offsets")" = "0" ]; then
    echo "저장된 오프셋이 없어 옮기지 않습니다."
    return
  fi

  curl -fsS -X PATCH "$CONNECT_URL/connectors/$name/offsets" \
    -H "Content-Type: application/json" \
    --data-binary @- <<< "$offsets"
  echo ""
}

register_connector() {
  local name="$1"
  local file="$2"
  local config existing old_prefix new_prefix

  config=$(render_connector "$file" | jq '.config')
  validate_config "$name" "$config"

  existing=$(curl -sf "$CONNECT_URL/connectors/$name" 2>/dev/null || true)

  if [ -n "$existing" ]; then
    echo "Connector '$name' already exists, updating config..."

    old_prefix=$(jq -r '.config["topic.prefix"]' <<< "$existing")
    new_prefix=$(jq -r '."topic.prefix"' <<< "$config")
    if [ "$old_prefix" != "$new_prefix" ]; then
      migrate_offsets "$name" "$old_prefix" "$new_prefix"
    fi
  else
    echo "Registering connector '$name'..."
  fi

  # PUT은 커넥터가 없으면 만들고 있으면 설정을 바꾼다.
  curl -fsS -X PUT "$CONNECT_URL/connectors/$name/config" \
    -H "Content-Type: application/json" \
    --data-binary @- \
    --output /dev/null <<< "$config"

  # 오프셋 이동 중에 멈춘 커넥터(이전 실행이 중단된 경우 포함)를 다시 시작한다.
  if [ -n "$existing" ] && [[ "$(connector_state "$name")" == STOPPED* ]]; then
    curl -fsS -X PUT "$CONNECT_URL/connectors/$name/resume"
  fi

  echo ""
}

wait_for_connect
register_connector "payment-outbox-connector"   "$SCRIPT_DIR/payment-outbox-connector.json"
register_connector "ticketing-outbox-connector" "$SCRIPT_DIR/ticketing-outbox-connector.json"

echo "All connectors registered."
curl -s "$CONNECT_URL/connectors" | jq .
