#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$(dirname "$0")/../../.."
source infra/scripts/isolated-demo.sh
profile=${1:-smoke}
case "$profile" in
  smoke|load|stress|spike|soak) ;;
  *) echo "Профили: smoke, load, stress, spike, soak" >&2; exit 2 ;;
esac
: "${DEMO_PASSWORD:?Укажите пароль пользователей DEMO}"
output="$(mktemp -d "${TMPDIR:-/tmp}/b2b-k6-$profile.XXXXXXXX")"
echo "Результаты: $output"
project=
monitor=
cleanup() {
  local result=$?
  touch "$output/stop"
  if [[ -n "$monitor" ]]; then
    wait "$monitor" || { echo "Ошибка мониторинга" >&2; result=1; }
  fi
  stop_demo || result=1
  exit "$result"
}
trap cleanup EXIT
export CORE_DB_NAME=b2b_load_test
start_demo k6 "${LOAD_HTTP_PORT:-18084}"
dir=infra/seed/load-gen
psql=("${compose[@]}" exec -T core-db psql -X -v ON_ERROR_STOP=1 -U postgres -d "$CORE_DB_NAME")
for seed in seed users; do
  "${psql[@]}" < "$dir/$seed.sql"
done

bash "$dir/monitor.sh" "$project" "$output" &
monitor=$!
status=0
docker run --rm --user "$(id -u):$(id -g)" -v "$output:/results" --network "${project}_default" -e DEMO_PASSWORD -e PROFILE="$profile" \
  -v "$PWD/$dir:/work:ro" grafana/k6:1.4.2 run --quiet --no-usage-report \
  --summary-export=/results/summary.json /work/scenarios.js \
  2>&1 | tee "$output/k6.log" || status=$?
"${psql[@]}" -c "COPY (SELECT status, count(*) FROM request GROUP BY status ORDER BY status) TO STDOUT WITH CSV HEADER" > "$output/status.csv"
exit "$status"
