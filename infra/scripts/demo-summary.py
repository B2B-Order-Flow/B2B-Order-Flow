"""Write a safe, count-only summary of the Playwright API JSON report."""

from __future__ import annotations

import json
import sys
from collections import Counter
from pathlib import Path
from typing import Any, Iterator


MINIMUM = {
    "access.spec.ts": 1,
    "scenarios.spec.ts": 2,
    "sc01.spec.ts": 1,
    "sc02.spec.ts": 2,
    "sc03.spec.ts": 1,
    "exports.spec.ts": 1,
}


def _iter_specs(suites: Any) -> tuple[Iterator[dict[str, Any]], bool]:
    malformed = False
    found: list[dict[str, Any]] = []

    def walk(suite: Any) -> None:
        nonlocal malformed
        if not isinstance(suite, dict):
            malformed = True
            return
        specs = suite.get("specs", [])
        children = suite.get("suites", [])
        if not isinstance(specs, list) or not isinstance(children, list):
            malformed = True
            return
        for spec in specs:
            if not isinstance(spec, dict) or not isinstance(spec.get("tests", []), list):
                malformed = True
                continue
            found.append(spec)
        for child in children:
            walk(child)

    if not isinstance(suites, list):
        return iter(()), True
    for suite in suites:
        walk(suite)
    return iter(found), malformed


def _has_fixme(test: dict[str, Any], results: list[Any]) -> bool:
    annotations = test.get("annotations", [])
    if isinstance(annotations, list) and any(
        isinstance(annotation, dict) and annotation.get("type") == "fixme" for annotation in annotations
    ):
        return True
    return any(
        isinstance(result, dict)
        and isinstance(result.get("annotations"), list)
        and any(
            isinstance(annotation, dict) and annotation.get("type") == "fixme"
            for annotation in result["annotations"]
        )
        for result in results
    )


def _failure_summary(runner_errors: int = 1) -> dict[str, Any]:
    return {
        "passed": 0,
        "skipped_placeholders": 0,
        "failed_or_unexpected": 0,
        "runner_errors": runner_errors,
        "missing_or_incomplete": sorted(MINIMUM),
    }


def summarize(report: Any) -> dict[str, Any]:
    if not isinstance(report, dict) or not isinstance(report.get("suites"), list):
        return _failure_summary()
    errors = report.get("errors")
    if not isinstance(errors, list):
        return _failure_summary()

    passed = Counter()
    skipped_fixme = failed = 0
    specs, malformed = _iter_specs(report["suites"])
    if malformed:
        return _failure_summary(max(1, len(errors)))

    for spec in specs:
        file_name = Path(str(spec.get("file", ""))).name
        for test in spec.get("tests", []):
            if not isinstance(test, dict):
                failed += 1
                continue
            if test.get("projectName") != "api":
                continue
            results = test.get("results")
            if not isinstance(results, list) or not results or any(not isinstance(item, dict) for item in results):
                failed += 1
                continue
            result_statuses = [item.get("status") for item in results]
            if (
                result_statuses == ["passed"]
                and test.get("status") == "expected"
                and test.get("expectedStatus") == "passed"
            ):
                passed[file_name] += 1
            elif (
                result_statuses == ["skipped"]
                and test.get("status") == "skipped"
                and file_name == "scenarios.spec.ts"
                and _has_fixme(test, results)
            ):
                skipped_fixme += 1
            else:
                failed += 1

    missing = sorted(name for name, count in MINIMUM.items() if passed[name] < count)
    return {
        "passed": sum(passed.values()),
        "skipped_placeholders": skipped_fixme,
        "failed_or_unexpected": failed,
        "runner_errors": len(errors),
        "missing_or_incomplete": missing,
    }


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    if len(args) != 2:
        print("Usage: demo-summary.py input.json output.json", file=sys.stderr)
        return 2

    input_path, output_path = map(Path, args)
    try:
        report = json.loads(input_path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError):
        summary = _failure_summary()
    else:
        summary = summarize(report)

    try:
        output_path.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    except OSError:
        print("Не удалось записать безопасную сводку DEMO", file=sys.stderr)
        return 1

    print(json.dumps(summary, indent=2))
    return int(bool(summary["failed_or_unexpected"] or summary["runner_errors"] or summary["missing_or_incomplete"]))


if __name__ == "__main__":
    raise SystemExit(main())
