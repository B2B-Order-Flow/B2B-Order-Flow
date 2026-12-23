#!/usr/bin/env python3
"""Измерения BFF для отдельного b2b_load_test, только стандартная библиотека."""

from __future__ import annotations

import csv
import io
import json
import os
import statistics
import sys
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen


BASE_URL = f"http://127.0.0.1:{os.getenv('HTTP_PORT', '18082')}"
PASSWORD = os.getenv("DEMO_PASSWORD")
REQUEST_TIMEOUT = 10
EXPORT_TIMEOUT = 90
REPEATS = 20
HISTORY_REPEATS = 30
CSV_EXPECTED = {f"REQ-2026-{n:06d}" for n in range(1, 10001)}


class BenchmarkError(RuntimeError):
    pass


def call(method: str, path: str, token: str | None = None, body: dict | None = None,
         timeout: int = REQUEST_TIMEOUT) -> tuple[int, bytes]:
    headers = {"Accept": "application/json"}
    payload = None
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if body is not None:
        headers["Content-Type"] = "application/json"
        payload = json.dumps(body).encode()
    request = Request(BASE_URL + path, data=payload, headers=headers, method=method)
    try:
        with urlopen(request, timeout=timeout) as response:
            return response.status, response.read()
    except HTTPError as exc:
        # Не выводить URL, response body, заголовки или токен.
        raise BenchmarkError(f"API вернул HTTP {exc.code} для {method} {path.split(chr(63))[0]}") from None
    except (URLError, TimeoutError, OSError) as exc:
        raise BenchmarkError(f"API недоступен или истёк таймаут для {method}") from None


def json_call(method: str, path: str, token: str | None = None,
              body: dict | None = None, timeout: int = REQUEST_TIMEOUT) -> dict:
    status, raw = call(method, path, token, body, timeout)
    if status < 200 or status >= 300:
        raise BenchmarkError(f"API вернул неожиданный HTTP {status} для {method}")
    try:
        parsed = json.loads(raw)
    except (UnicodeDecodeError, json.JSONDecodeError):
        raise BenchmarkError(f"API вернул некорректный JSON для {method}") from None
    if not isinstance(parsed, dict):
        raise BenchmarkError(f"API вернул неожиданный JSON для {method}")
    return parsed


def percentile95(samples: list[float]) -> float:
    ordered = sorted(samples)
    return ordered[max(0, (95 * len(ordered) + 99) // 100 - 1)]


def measure(name: str, operation, repeats: int = REPEATS) -> dict:
    samples = []
    for _ in range(repeats):
        started = time.perf_counter()
        operation()
        samples.append((time.perf_counter() - started) * 1000)
    return {"operation": name, "samples": len(samples), "p95_ms": round(percentile95(samples), 2),
            "median_ms": round(statistics.median(samples), 2)}


def list_items(data: dict) -> list[dict]:
    for key in ("content", "items", "requests", "stages"):
        value = data.get(key)
        if isinstance(value, list):
            return [item for item in value if isinstance(item, dict)]
    raise BenchmarkError("Ответ списка не содержит ожидаемого массива")


def total_elements(data: dict) -> int | None:
    for key in ("totalElements", "total", "totalCount"):
        value = data.get(key)
        if isinstance(value, int):
            return value
    page = data.get("page")
    if isinstance(page, dict):
        return total_elements(page)
    return None


def main() -> int:
    if not PASSWORD:
        raise BenchmarkError("Установите DEMO_PASSWORD в окружении")

    login_samples: list[float] = []
    token = ""
    # Nginx DEMO допускает 600 входов в минуту. Пауза не входит в замер.
    for index in range(REPEATS):
        if index:
            time.sleep(0.11)
        start = time.perf_counter()
        result = json_call("POST", "/api/v1/auth/login", body={"login": "m.gromov", "password": PASSWORD})
        login_samples.append((time.perf_counter() - start) * 1000)
        token = result.get("accessToken", "")
        if not isinstance(token, str) or not token:
            raise BenchmarkError("В ответе входа нет токена")

    list_path = "/api/v1/requests?" + urlencode({"page": 0, "size": 20})
    list_result = json_call("GET", list_path, token)
    if not list_items(list_result):
        raise BenchmarkError("Список заявок пуст")

    archive_path = "/api/v1/archive/requests?" + urlencode([
        ("status", "CLOSED"), ("page", "0"), ("size", "20"), ("sort", "closedAt,desc")
    ])
    archive_result = json_call("GET", archive_path, token)
    archive_items = list_items(archive_result)
    if not archive_items:
        raise BenchmarkError("Архив не содержит заявок")
    if total_elements(archive_result) != 10000:
        raise BenchmarkError("Архив CLOSED не содержит ожидаемые 10000 синтетических заявок")
    candidate = next((x for x in archive_items if str(x.get("number", "")).startswith("REQ-2026-")), None)
    if not candidate:
        raise BenchmarkError("В архиве не найдена синтетическая заявка")
    request_id = candidate.get("id")
    if not isinstance(request_id, str) or not request_id:
        raise BenchmarkError("В архивной заявке отсутствует id")

    queue_path = "/api/v1/stages?" + urlencode({"queueRole": "B2B_HEAD", "status": "QUEUED", "page": 0, "size": 20})
    queue_result = json_call("GET", queue_path, token)
    if len(list_items(queue_result)) != 20:
        raise BenchmarkError("В очереди B2B_HEAD ожидалось 20 этапов")
    history_path = f"/api/v1/requests/{request_id}/history"
    if not list_items(json_call("GET", history_path, token)):
        raise BenchmarkError("История синтетической заявки пуста")

    timings = [{"operation": "login", "samples": REPEATS,
                "p95_ms": round(percentile95(login_samples), 2),
                "median_ms": round(statistics.median(login_samples), 2)}]
    timings.append(measure("requests_list_20", lambda: json_call("GET", list_path, token)))
    timings.append(measure("archive_closed_list_20", lambda: json_call("GET", archive_path, token)))
    timings.append(measure("request_card", lambda: json_call("GET", f"/api/v1/requests/{request_id}", token)))
    timings.append(measure("request_sla", lambda: json_call("GET", f"/api/v1/requests/{request_id}/sla", token)))
    timings.append(measure("stage_queue", lambda: json_call("GET", queue_path, token)))
    timings.append(measure("request_history", lambda: json_call("GET", history_path, token), HISTORY_REPEATS))

    export_times = []
    exported_rows = 0
    for _ in range(REPEATS):
        started = time.perf_counter()
        created = json_call("POST", "/api/v1/exports/requests", token,
                            {"format": "CSV", "filters": {"status": ["CLOSED"]}}, EXPORT_TIMEOUT)
        export_id = created.get("id")
        if not isinstance(export_id, str) or not export_id:
            raise BenchmarkError("В ответе экспорта нет id")
        deadline = time.monotonic() + EXPORT_TIMEOUT
        while True:
            status_data = json_call("GET", f"/api/v1/exports/{export_id}", token, timeout=REQUEST_TIMEOUT)
            state = status_data.get("status")
            if state == "READY":
                break
            if state not in ("QUEUED", "RUNNING"):
                raise BenchmarkError("Экспорт завершился без READY")
            if time.monotonic() >= deadline:
                raise BenchmarkError("Истёк таймаут ожидания READY")
            time.sleep(0.5)

        download_url = status_data.get("downloadUrl")
        if not isinstance(download_url, str) or not download_url.startswith("/api/v1/exports/"):
            raise BenchmarkError("READY не содержит ожидаемый путь скачивания")
        download_status, csv_bytes = call("GET", download_url, token, timeout=EXPORT_TIMEOUT)
        if download_status != 200:
            raise BenchmarkError(f"Скачивание CSV завершилось HTTP {download_status}")
        if not csv_bytes.startswith(b"\xef\xbb\xbf"):
            raise BenchmarkError("CSV не содержит UTF-8 BOM")
        try:
            rows = list(csv.reader(io.StringIO(csv_bytes.decode("utf-8-sig"), newline=""), delimiter=";"))
        except (UnicodeDecodeError, csv.Error):
            raise BenchmarkError("CSV имеет неверный UTF-8 или CSV формат") from None
        if len(rows) != 10001 or not rows:
            raise BenchmarkError(f"CSV содержит {max(0, len(rows) - 1)} строк вместо 10000")
        header = rows[0]
        try:
            number_index = header.index("number")
        except ValueError:
            raise BenchmarkError("В заголовке CSV нет столбца number") from None
        numbers = {row[number_index] for row in rows[1:] if len(row) > number_index}
        if len(numbers) != 10000 or numbers != CSV_EXPECTED:
            raise BenchmarkError("CSV не совпадает с точным набором 10000 номеров закрытых заявок")
        exported_rows = len(numbers)
        export_times.append((time.perf_counter() - started) * 1000)
    timings.append({"operation": "csv_10000_ready_and_download", "samples": len(export_times),
                    "rows": exported_rows, "p95_ms": round(percentile95(export_times), 2),
                    "median_ms": round(statistics.median(export_times), 2)})

    print(json.dumps({"base_url": BASE_URL, "account": "m.gromov", "results": timings}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except BenchmarkError as exc:
        print(json.dumps({"error": str(exc)}, ensure_ascii=False), file=sys.stderr)
        raise SystemExit(1)
