"""Краткий разбор локального прогона k6. Запуск: python3 report.py <каталог>."""

import csv
import json
import re
import sys
from datetime import datetime
from pathlib import Path


def memory_mib(value):
    amount, unit = re.fullmatch(r"([0-9.]+)([A-Za-z]+)", value.split()[0]).groups()
    return float(amount) * {"B": 1 / 1048576, "KiB": 1 / 1024, "MiB": 1, "GiB": 1024}[unit]


def rows(path):
    with path.open(encoding="utf-8") as file:
        return list(csv.DictReader(file))


def report(folder):
    metrics = json.loads((folder / "summary.json").read_text(encoding="utf-8"))["metrics"]
    samples = rows(folder / "monitor.csv")
    db = [s for s in samples if s["kind"] == "postgres"]
    times = [datetime.fromisoformat(s["timestamp_utc"].replace("Z", "+00:00")) for s in db]
    gaps = [(b - a).total_seconds() for a, b in zip(times, times[1:])]
    statuses = {s["status"]: int(s["count"]) for s in rows(folder / "status.csv")}
    failed = [key for key, m in metrics.items() if any(m.get("thresholds", {}).values())]
    warnings = []
    if not gaps or max(gaps) > 45 or min(gaps) <= 0:
        warnings.append("В мониторинге есть перерыв или недостаточно данных")
    total = metrics["http_reqs"]
    failures = metrics["http_req_failed"]["passes"]
    print(f"HTTP: {total['count']}, RPS: {total['rate']:.2f}, ошибок: {failures}, "
          f"429: {metrics['rate_limited']['count']}, 5xx: {metrics['server_errors']['count']}")
    completed = metrics["completed_flows"]["count"]
    closed = statuses.get("CLOSED", 0) - 10000
    created = sum(statuses.values()) - 20000
    print(f"Создано: {created}, закрыто: {closed}, проверено SC-01: {completed}, "
          f"CSV: {metrics['exports_ok']['count']}, неудачных итераций: {metrics['failed_iterations']['count']}")
    if not (created == closed == completed and completed > 0):
        warnings.append("Число заявок в БД расходится с успешными сценариями")
    if not metrics["exports_ok"]["count"] or not metrics["full_cards_ok"]["count"]:
        warnings.append("Нет успешных CSV или сборок карточки")
    print("Операция / замеры / p95 / p99, мс")
    for name in ("login", "list", "queue", "full_card", "history", "submit", "action", "archive", "csv"):
        m = metrics.get(name + "_ms", {})
        if not m.get("count"):
            warnings.append(f"Нет замеров {name}")
            continue
        print(f"{name:12} {m['count']:7} {m['p(95)']:9.2f} {m['p(99)']:9.2f}")
    print("Ступень / HTTP-ошибки / запросы / p95 успешных, мс")
    for name in sorted((k for k in metrics if k.startswith("step_") and k.endswith("_failed")),
                       key=lambda k: int(k.split("_")[1])):
        key = name[:-7]
        rate = metrics[name]
        latency = metrics.get(key + "_ms", {}).get("p(95)")
        print(key, rate["passes"], rate["passes"] + rate["fails"], round(latency, 2) if latency is not None else "—")
    print("Наибольшие значения в снимках Docker")
    for service in ("core-service", "core-db", "bff-gateway", "nginx"):
        data = [s for s in samples if s["container"] == service + "-1"]
        if not data:
            warnings.append(f"Нет снимков {service}")
            continue
        cpu = max(float(s["cpu_percent"].rstrip("%")) for s in data)
        mem = max(memory_mib(s["memory_usage"]) for s in data)
        print(f"{service}: {cpu:.1f}% CPU, {mem:.1f} МиБ")
    if db:
        print("PostgreSQL, максимум активных/всего/ожидающих блокировку:",
              *(max(int(s[k]) for s in db) for k in ("active_connections", "total_connections", "waiting_locks")))
    if failed:
        print("Нарушены пороги:", ", ".join(sorted(failed)))
    for warning in warnings:
        print(warning)
    return int(bool(failed or warnings))


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("Укажите один каталог результатов")
    sys.exit(report(Path(sys.argv[1])))
