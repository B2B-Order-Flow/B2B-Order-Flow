import contextlib
import importlib.util
import io
import json
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("check-demo-logs.py")
SPEC = importlib.util.spec_from_file_location("check_demo_logs", SCRIPT)
checker = importlib.util.module_from_spec(SPEC)
assert SPEC and SPEC.loader
SPEC.loader.exec_module(checker)


class CheckDemoLogsTests(unittest.TestCase):
    def setUp(self):
        self.output = io.StringIO()
        for redirect in (contextlib.redirect_stdout, contextlib.redirect_stderr):
            stream = redirect(self.output)
            stream.__enter__()
            self.addCleanup(stream.__exit__, None, None, None)
        self.temp = tempfile.TemporaryDirectory()
        self.directory = Path(self.temp.name)
        for name in checker.REQUIRED_LOGS:
            (self.directory / name).write_text('event="healthy"\n', encoding="utf-8")

    def tearDown(self):
        self.temp.cleanup()

    def test_clean_logs_and_safe_field_names_pass(self):
        for name in checker.REQUIRED_LOGS:
            (self.directory / name).write_text(
                '{"password":null,"token":null,"inn":null,"message":"healthy"}\n', encoding="utf-8"
            )
        self.assertEqual(checker.scan(self.directory, {}), (0, 0))

    def test_empty_and_missing_logs_fail(self):
        (self.directory / "nginx.log").write_text(" \n", encoding="utf-8")
        self.assertEqual(checker.scan(self.directory, {})[0], 2)
        (self.directory / "nginx.log").unlink()
        self.assertEqual(checker.scan(self.directory, {})[0], 2)

    def test_environment_secret_detected_after_url_decode_without_printing(self):
        (self.directory / "core-service.log").write_text("token=private%2Ddemo%2Dsecret\n", encoding="utf-8")
        status, hits = checker.scan(self.directory, {"INTERNAL_TOKEN": "private-demo-secret"})
        self.assertEqual((status, hits), (1, 1))
        self.assertNotIn("private", self.output.getvalue())

    def test_core_database_passwords_are_checked(self):
        (self.directory / "core-service.log").write_text("credential exposed\n", encoding="utf-8")
        status, hits = checker.scan(self.directory, {"CORE_DB_MIGRATION_PASSWORD": "credential exposed"})
        self.assertEqual((status, hits), (1, 1))

    def test_password_bearer_download_token_and_external_body_detected(self):
        cases = (
            'password="demo-secret"',
            '{"password":"demo-secret"}',
            '"X-Internal-Token":"private-secret"',
            "Authorization: Bearer eyJabcdefgh.ijklmnop.qrstuvwx",
            "/download?token=hidden-value",
            'responseBody={"inn":"7701123451","debtAmount":"500.00"}',
            json.dumps({"responseBody": json.dumps({"inn": "7701123451"})}),
        )
        for case in cases:
            with self.subTest(case=case):
                (self.directory / "bff-gateway.log").write_text(case + "\n", encoding="utf-8")
                self.assertEqual(checker.scan(self.directory, {})[0], 1)

    def test_summary_is_grouped_by_service_and_type(self):
        (self.directory / "bff-gateway.log").write_text('{"password":"secret"}\n', encoding="utf-8")
        status, hits = checker.scan(self.directory, {})
        self.assertEqual((status, hits), (1, 1))
        self.assertIn("bff-gateway/password=1", self.output.getvalue())


if __name__ == "__main__":
    unittest.main()
