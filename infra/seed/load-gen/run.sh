#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$(dirname "$0")/../../.."
source infra/scripts/isolated-demo.sh
: "${DEMO_PASSWORD:?Укажите пароль пользователей DEMO}"
output="$(mktemp -d "${TMPDIR:-/tmp}/b2b-load.XXXXXXXX")"
echo "Результаты: $output"
project=
trap stop_demo EXIT
export CORE_DB_NAME=b2b_load_test
start_demo load "${LOAD_HTTP_PORT:-18082}"
psql=("${compose[@]}" exec -T core-db psql -X -v ON_ERROR_STOP=1 -U postgres -d "$CORE_DB_NAME")
"${psql[@]}" < infra/seed/load-gen/seed.sql
"${psql[@]}" < infra/seed/load-gen/explain.sql > "$output/explain.txt"
python3 infra/seed/load-gen/benchmark.py | tee "$output/benchmark.json"
