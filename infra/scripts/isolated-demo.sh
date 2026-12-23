#!/usr/bin/env bash
# Общий запуск для двух одноразовых стендов. Вызывать через source из корня проекта.
start_demo() {
  local prefix="$1" port="$2"
  if [[ ! "$port" =~ ^[1-9][0-9]{0,4}$ ]] || (( port > 65535 )); then
    echo "Некорректный номер порта" >&2
    return 2
  fi
  local nonce
  nonce="$(openssl rand -hex 12)"
  project="b2b-${prefix}-$nonce"
  compose=(docker compose -p "$project" --env-file .env.example -f infra/compose.yaml -f infra/compose.demo.yaml)
  HTTP_PORT="$port"
  JWT_SECRET="$(openssl rand -hex 32)"
  INTERNAL_TOKEN="$(openssl rand -hex 32)"
  CORE_DB_ADMIN_PASSWORD="$(openssl rand -hex 32)"
  CORE_DB_MIGRATION_PASSWORD="$(openssl rand -hex 32)"
  CORE_DB_APP_PASSWORD="$(openssl rand -hex 32)"
  CORE_DB_BACKUP_PASSWORD="$(openssl rand -hex 32)"
  export HTTP_PORT JWT_SECRET INTERNAL_TOKEN CORE_DB_ADMIN_PASSWORD CORE_DB_MIGRATION_PASSWORD
  export CORE_DB_APP_PASSWORD CORE_DB_BACKUP_PASSWORD
  "${compose[@]}" up -d --wait --wait-timeout 240 --build
}

stop_demo() {
  if [[ -n "${project:-}" ]]; then
    "${compose[@]}" down -v --rmi local || {
      echo "Не удалось удалить временный проект $project" >&2
      return 1
    }
  fi
}
