#!/usr/bin/env python3
"""Check captured demo logs for configured credentials and likely secret leaks."""

from __future__ import annotations

import argparse
import os
import re
import sys
from pathlib import Path
from urllib.parse import unquote

REQUIRED_LOGS = ("core-service.log", "bff-gateway.log", "nginx.log")
SECRET_ENV = (
    "DEMO_PASSWORD", "JWT_SECRET", "INTERNAL_TOKEN",
    "CORE_DB_APP_PASSWORD", "CORE_DB_ADMIN_PASSWORD",
    "CORE_DB_BACKUP_PASSWORD", "CORE_DB_MIGRATION_PASSWORD",
)
# Разрешаем кавычки вокруг имён полей в JSON. Пустое поле не содержит секрета.
def field(keys: str) -> re.Pattern:
    return re.compile(
        rf"""(?i)\b(?:{keys})\b["']?\s*[:=]\s*(?!null\b)["']?[^\s,;}}"']+"""
    )


PATTERNS = (
    ("password", field("password|passwd|pwd")),
    ("internal token", field("x[-_]internal[-_]token|internal[-_]token")),
    ("authorization", re.compile(r"(?i)\bBearer\s+[A-Za-z0-9._~+/-]+=*")),
    ("JWT", re.compile(r"\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b")),
    ("download token", re.compile(r"""(?i)[?&]token=[^\s&#"']+""")),
    ("external response", field("inn|debtAmount|ogrn|kpp|legalAddress|assignedManagerLogin")),
    ("response body", re.compile(r"""(?i)\b(?:body|responseBody)["']?\s*[=:]\s*["']?[{\[]""")),
)


def _decoded_forms(line: str) -> set[str]:
    # Ограничиваем глубину, включая JSON внутри сообщения логгера.
    forms = {line}
    for _ in range(3):
        decoded = unquote(line).replace(r'\u003d', '=').replace(r'\u0026', '&')
        decoded = decoded.replace(r'\"', '"').replace(r"\\", "\\")
        if decoded == line:
            break
        forms.add(decoded)
        line = decoded
    return forms


def scan(directory: Path, env: dict[str, str] | None = None) -> tuple[int, int]:
    env = os.environ if env is None else env
    missing = [name for name in REQUIRED_LOGS if not (directory / name).is_file()]
    if missing:
        print(f"ERROR: missing required log files ({len(missing)})", file=sys.stderr)
        return 2, 0

    configured = [(name, env[name]) for name in SECRET_ENV if env.get(name)]
    hits: dict[tuple[str, str], int] = {}
    for filename in REQUIRED_LOGS:
        path = directory / filename
        try:
            raw = path.read_text(encoding="utf-8")
        except (OSError, UnicodeError):
            print(f"ERROR: cannot read log file: {filename}", file=sys.stderr)
            return 2, sum(hits.values())
        if not raw.strip():
            print(f"ERROR: empty log file: {filename}", file=sys.stderr)
            return 2, sum(hits.values())
        for line in raw.splitlines():
            forms = _decoded_forms(line)
            kinds = {name for name, secret in configured if any(secret in form for form in forms)}
            kinds.update(label for label, pattern in PATTERNS if any(pattern.search(form) for form in forms))
            for kind in kinds:
                key = (path.stem, kind)
                hits[key] = hits.get(key, 0) + 1
    if hits:
        summary = ", ".join(f"{service}/{kind}={count}" for (service, kind), count in sorted(hits.items()))
        print(f"FAIL: detected possible leaks by service/type ({summary}); log contents omitted", file=sys.stderr)
        return 1, sum(hits.values())
    print("OK: required logs are non-empty and no configured secrets or leak patterns were found")
    return 0, 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log_directory", type=Path, help="directory containing the three captured log files")
    args = parser.parse_args(argv)
    return scan(args.log_directory)[0]


if __name__ == "__main__":
    raise SystemExit(main())
