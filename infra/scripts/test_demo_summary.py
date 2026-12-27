import contextlib
import importlib.util
import io
import json
import tempfile
import unittest
from pathlib import Path


MODULE_PATH = Path(__file__).with_name("demo-summary.py")
SPEC = importlib.util.spec_from_file_location("demo_summary", MODULE_PATH)
demo_summary = importlib.util.module_from_spec(SPEC)
assert SPEC is not None and SPEC.loader is not None
SPEC.loader.exec_module(demo_summary)


def api_test(status="expected", expected_status="passed", result_status="passed", annotations=None):
    return {
        "projectName": "api",
        "status": status,
        "expectedStatus": expected_status,
        "annotations": annotations or [],
        "results": [{"status": result_status, "annotations": annotations or []}],
    }


def report_for_minimum():
    suites = []
    for file_name, count in demo_summary.MINIMUM.items():
        suites.append(
            {
                "specs": [{"file": f"tests/api/{file_name}", "tests": [api_test() for _ in range(count)]}],
                "suites": [],
            }
        )
    return {"suites": suites, "errors": [], "stats": {}}


class DemoSummaryTests(unittest.TestCase):
    def test_empty_report_is_safe_failure_summary(self):
        summary = demo_summary.summarize({})
        self.assertEqual(summary["runner_errors"], 1)
        self.assertEqual(summary["passed"], 0)
        self.assertNotIn("message", summary)

    def test_incomplete_report_is_marked_missing(self):
        summary = demo_summary.summarize({"suites": [], "errors": []})
        self.assertEqual(summary["missing_or_incomplete"], sorted(demo_summary.MINIMUM))
        self.assertEqual(summary["failed_or_unexpected"], 0)

    def test_fixme_and_skip_both_fail(self):
        fixme = {"type": "fixme", "description": "private detail"}
        report = {
            "suites": [
                {
                    "specs": [
                        {
                            "file": "/repo/tests/api/scenarios.spec.ts",
                            "title": "EC-17: удалённый сотрудник",
                            "tests": [api_test("skipped", "skipped", "skipped", [fixme])],
                        },
                        {
                            "file": "/repo/tests/api/access.spec.ts",
                            "tests": [api_test("skipped", "skipped", "skipped", [{"type": "skip"}])],
                        },
                    ],
                    "suites": [],
                }
            ],
            "errors": [],
        }
        summary = demo_summary.summarize(report)
        self.assertEqual(summary["skipped_placeholders"], 0)
        self.assertEqual(summary["failed_or_unexpected"], 2)
        self.assertNotIn("private detail", json.dumps(summary))

    def test_unrelated_fixme_and_missing_suite_fail(self):
        report = report_for_minimum()
        report["suites"] = [suite for suite in report["suites"]
                            if not suite["specs"][0]["file"].endswith("/decisions.spec.ts")]
        report["suites"].append({"specs": [{
            "file": "scenarios.spec.ts", "title": "EC-03: долг",
            "tests": [api_test("skipped", "skipped", "skipped", [{"type": "fixme"}])],
        }]})
        summary = demo_summary.summarize(report)
        self.assertEqual(summary["failed_or_unexpected"], 1)
        self.assertEqual(summary["missing_or_incomplete"], ["decisions.spec.ts"])

    def test_minimum_success_has_no_failures(self):
        summary = demo_summary.summarize(report_for_minimum())
        self.assertEqual(summary["passed"], sum(demo_summary.MINIMUM.values()))
        self.assertEqual(summary["failed_or_unexpected"], 0)
        self.assertEqual(summary["runner_errors"], 0)
        self.assertEqual(summary["missing_or_incomplete"], [])

    def test_test_and_runner_errors_do_not_leak_details(self):
        report = {
            "suites": [
                {
                    "specs": [
                        {
                            "file": "/repo/tests/api/access.spec.ts",
                            "tests": [api_test("unexpected", "passed", "failed")],
                        }
                    ],
                    "suites": [],
                }
            ],
            "errors": [{"message": "secret-token-should-not-leak"}],
        }
        summary = demo_summary.summarize(report)
        serialized = json.dumps(summary)
        self.assertEqual(summary["failed_or_unexpected"], 1)
        self.assertEqual(summary["runner_errors"], 1)
        self.assertNotIn("secret-token-should-not-leak", serialized)

    def test_empty_input_writes_only_safe_summary(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "input.json"
            output = Path(directory) / "output.json"
            source.write_text("", encoding="utf-8")
            with contextlib.redirect_stdout(io.StringIO()) as stdout:
                result = demo_summary.main([str(source), str(output)])
            self.assertNotIn(str(source), stdout.getvalue())
            data = output.read_text(encoding="utf-8")
            self.assertEqual(result, 1)
            self.assertEqual(json.loads(data)["runner_errors"], 1)
            self.assertNotIn(str(source), data)


if __name__ == "__main__":
    unittest.main()
