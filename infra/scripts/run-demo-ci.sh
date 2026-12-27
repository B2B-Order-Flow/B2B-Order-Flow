#!/usr/bin/env bash
set -Eeuo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$repo_root"

if [[ -z "${DEMO_PASSWORD:-}" ]]; then
  echo "ERROR: DEMO_PASSWORD is required; refusing to build or start DEMO" >&2
  exit 2
fi

if [[ -z "${RUNNER_TEMP:-}" ]]; then
  echo "ERROR: RUNNER_TEMP is required" >&2
  exit 2
fi

source infra/scripts/isolated-demo.sh
project=
umask 077
work_dir="$(mktemp -d "${RUNNER_TEMP%/}/b2b-demo-ci.XXXXXX")"
chmod 700 "$work_dir"
report_json="$work_dir/playwright-report.json"
report_stderr="$work_dir/playwright-stderr.log"
logs_dir="$work_dir/logs"
mkdir -m 700 "$logs_dir"
cleanup() {
  local result=$?
  stop_demo || result=1
  rm -rf "$work_dir"
  exit "$result"
}
trap cleanup EXIT
start_demo ci "${HTTP_PORT:-18080}"
"${compose[@]}" exec -T core-db sh -ec 'psql -v ON_ERROR_STOP=1 -U postgres -d "$POSTGRES_DB"' <<'SQL'
-- EC-18. Отдельный сотрудник, роли штатных пользователей не меняются.
with manager as (
  insert into app_user (login, password_hash, full_name, email)
  select 'qa.dual', password_hash, 'Тест двух ролей', 'qa.dual@demo.test'
  from app_user where login = 'a.smirnova'
  returning id
)
insert into operator_role (user_id, role)
select id, role from manager cross join (values ('SALES_MANAGER'), ('FINANCE_CONTROLLER')) roles(role);
SQL
log_status=0

set +e
(cd tests/e2e && DEMO_FRESH=1 API_URL="http://127.0.0.1:$HTTP_PORT" DEMO_PASSWORD="$DEMO_PASSWORD" \
  PLAYWRIGHT_HTML_OUTPUT_DIR="$work_dir/playwright-html" \
  node ./node_modules/@playwright/test/cli.js test --project=api --reporter=json --output="$work_dir/playwright-output") \
  >"$report_json" 2>"$report_stderr"
test_status=$?
set -e

for service in core-service bff-gateway nginx; do
  if ! "${compose[@]}" logs --no-log-prefix --no-color "$service" >"$logs_dir/$service.log" 2>/dev/null; then
    log_status=1
    : >"$logs_dir/$service.log"
  fi
done

if ! python3 infra/scripts/check-demo-logs.py "$logs_dir"; then
  log_status=1
fi

python3 infra/scripts/demo-summary.py "$report_json" "$RUNNER_TEMP/demo-summary.json" || exit 1
if (( test_status || log_status )); then
  echo "Ошибка DEMO: Playwright=$test_status, проверка логов=$log_status" >&2
  exit 1
fi
