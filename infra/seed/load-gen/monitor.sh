#!/usr/bin/env bash
set -euo pipefail
umask 077

if [[ $# -ne 2 ]]; then
    echo "Использование: $0 <project> <outputDir>" >&2
    exit 2
fi

project=$1
output_dir=$2
if [[ ! "$project" =~ ^b2b-k6-[[:xdigit:]]{24}$ ]]; then
    echo "Отказ: недопустимое имя Compose project" >&2
    exit 2
fi
if [[ ! -d "$output_dir" || ! -w "$output_dir" ]]; then
    echo "Отказ: outputDir должен быть доступным для записи каталогом" >&2
    exit 2
fi

csv="$output_dir/monitor.csv"
if [[ -e "$csv" ]]; then
    echo "Отказ: файл уже существует: $csv" >&2
    exit 2
fi
printf 'timestamp_utc,kind,container,cpu_percent,memory_usage,memory_percent,active_connections,total_connections,waiting_locks,request_count\n' > "$csv"
compose=(docker compose -p "$project" --env-file .env.example -f infra/compose.yaml -f infra/compose.demo.yaml)

while [[ ! -e "$output_dir/stop" ]]; do
    timestamp=$(date -u '+%Y-%m-%dT%H:%M:%SZ')
    ids=()
    while IFS= read -r id; do
        [[ -z "$id" ]] || ids+=("$id")
    done < <("${compose[@]}" ps -q)
    [[ ${#ids[@]} -gt 0 ]] || exit 1
    docker stats --no-stream --format '{{.Name}},{{.CPUPerc}},{{.MemUsage}},{{.MemPerc}}' "${ids[@]}" |
        while IFS=, read -r name cpu memory mem_percent; do
            printf '%s,docker,%s,%s,%s,%s,,,,\n' "$timestamp" "${name#"$project"-}" "$cpu" "$memory" "$mem_percent" >> "$csv"
        done

    pg_metrics=$("${compose[@]}" exec -T core-db psql -X -A -t -F ',' -v ON_ERROR_STOP=1 -U postgres -d b2b_load_test -c \
        "SELECT count(*) FILTER (WHERE state = 'active'), count(*), count(*) FILTER (WHERE wait_event_type = 'Lock'), (SELECT count(*) FROM request) FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid();")
    printf '%s,postgres,core-db,,,,%s\n' "$timestamp" "$pg_metrics" >> "$csv"

    sleep 15
done
