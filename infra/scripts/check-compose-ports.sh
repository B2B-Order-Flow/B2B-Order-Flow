#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"

compose=(docker compose --env-file .env.example -f infra/compose.yaml)

check_config() {
  local label="$1"
  local variant="$2"
  shift 2
  local json
  json="$("${compose[@]}" "$@" config --format json)"

  if ! jq -e '
    [.services | to_entries[] | select(.value.network_mode == "host")] | length == 0
  ' <<<"$json" >/dev/null; then
    echo "$label: network_mode: host запрещён" >&2
    return 1
  fi

  if ! jq -e --arg http_port "${HTTP_PORT:-80}" --arg variant "$variant" '
    def expected:
      ({nginx: [{host_ip: "127.0.0.1", target: 8080, published: $http_port, protocol: "tcp"}]}
       + (if $variant == "app" then {"bff-gateway": [{host_ip: "127.0.0.1", target: 8000, published: "8000", protocol: "tcp"}]}
          elif $variant == "mocks" then {
            "mock-crm": [{host_ip: "127.0.0.1", target: 8080, published: "8081", protocol: "tcp"}],
            "mock-billing": [{host_ip: "127.0.0.1", target: 8080, published: "8082", protocol: "tcp"}],
            "mock-registry": [{host_ip: "127.0.0.1", target: 8080, published: "8083", protocol: "tcp"}]
          } else {} end));
    def actual:
      [.services | to_entries[] | select(.value.ports != null) |
        {key: .key, value: [.value.ports[] |
          {host_ip: (.host_ip // "0.0.0.0"), target: .target,
           published: (.published | tostring), protocol: .protocol}]}] | from_entries;
    actual == expected
  ' <<<"$json" >/dev/null; then
    echo "$label: опубликованные порты не соответствуют базовому контракту" >&2
    return 1
  fi
  echo "$label: OK"
}

check_config "base" "base"
check_config "demo" "base" -f infra/compose.demo.yaml

# Для отладочных конфигураций также сверяем адрес, протокол и порт назначения.
check_config "app ports" "app" -f infra/compose.app-ports.yaml
check_config "mocks ports" "mocks" -f infra/compose.mocks-ports.yaml
