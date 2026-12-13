import re
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from datetime import datetime
from html import escape
from io import StringIO
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent.parent))

from classify_failure import classify_failure
from report_retried_tests import MAX_ATTEMPTS, Report, format_report, main, retried_tests

PASSED = '<testcase name="{0}" classname="a.B"/>'
FAILED = '<testcase name="{0}" classname="a.B"><failure message="boom {1}">trace</failure></testcase>'
ERRORED = '<testcase name="{0}" classname="a.B"><error message="boom"/></testcase>'
SKIPPED = '<testcase name="{0}" classname="a.B"><skipped/></testcase>'
RETRY_CONFIG = Path(__file__).parents[3] / "build-logic/src/main/kotlin/conventions/test-retry.gradle.kts"
STARTED = "2026-12-04T17:10:34Z"
FRESH = "2026-12-04T17:13:34.628Z"
TESTKIT_429 = (
    "Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/2.3.21/"
    "kotlin-stdlib-2.3.21.pom'. Received status code 429 from server: Too Many Requests"
)


def write_suite(root, module, cases, timestamp=""):
    results = Path(root, module, "build", "test-results", "test")
    results.mkdir(parents=True)
    (results / "TEST-a.B.xml").write_text(f'<testsuite timestamp="{timestamp}">{"".join(cases)}</testsuite>')
    return results


class TestRetriedTests(unittest.TestCase):

    def scan(self, cases):
        with tempfile.TemporaryDirectory() as root:
            write_suite(root, "core/engine", cases)
            return retried_tests(root)

    def test_lists_a_test_that_failed_then_passed(self):
        rows = self.scan([FAILED.format("t", ""), ERRORED.format("t"), PASSED.format("t")]).rows
        self.assertEqual(rows, [("core/engine", "a.B > t", 2, "")])

    def test_ignores_tests_without_a_failure_followed_by_a_pass(self):
        report = self.scan(
            [FAILED.format("red", "")] * 3
            + [PASSED.format("green"), FAILED.format("t", ""), SKIPPED.format("t")]
            + [FAILED.format("dup", ""), PASSED.format("dup")] * 3
        )
        self.assertEqual((report.rows, report.retries_off), ([], []))

    def test_skips_a_task_whose_failed_test_was_never_retried(self):
        report = self.scan([FAILED.format("red", ""), FAILED.format("dup", ""), PASSED.format("dup")])
        self.assertEqual((report.rows, report.retries_off), ([], ["core/engine"]))

    def test_skips_suites_that_ran_before_the_run_started(self):
        with tempfile.TemporaryDirectory() as root:
            cases = [FAILED.format("t", ""), PASSED.format("t")]
            write_suite(root, "old", cases, "2026-11-11T14:30:29.924Z")
            write_suite(root, "new", cases, "2026-11-12T07:41:02.103Z")
            report = retried_tests(root, datetime.fromisoformat("2026-11-12T07:35:05Z"))
            self.assertEqual((report.rows, report.cached), ([("new", "a.B > t", 1, "")], 1))

    def test_names_the_root_project(self):
        with tempfile.TemporaryDirectory() as root:
            write_suite(root, "", [FAILED.format("t", ""), PASSED.format("t")])
            self.assertEqual(retried_tests(root).rows[0][0], ".")

    def test_reports_the_kotest_seed(self):
        rows = self.scan([FAILED.format("t", "Repeat this test by using seed -42"), PASSED.format("t")]).rows
        self.assertEqual(rows[0][3], "-42")

    def test_skips_xml_outside_test_results(self):
        with tempfile.TemporaryDirectory() as root:
            Path(root, "report.xml").write_text("<testsuite>" + FAILED.format("t", "") + PASSED.format("t") + "</testsuite>")
            self.assertEqual(retried_tests(root), Report())

    def test_skips_unreadable_xml(self):
        with tempfile.TemporaryDirectory() as root:
            results = write_suite(root, "core/engine", [FAILED.format("t", ""), PASSED.format("t")])
            (results / "TEST-entities.xml").write_text('<!DOCTYPE t [<!ENTITY a "a">]><testsuite>&a;</testsuite>')
            (results / "TEST-truncated.xml").write_text("<testsuite><testcase")
            report = retried_tests(root)
            self.assertEqual((report.rows, report.scanned), ([("core/engine", "a.B > t", 1, "")], 1))

    def test_max_attempts_matches_the_gradle_retry_config(self):
        max_retries = re.search(r"maxRetries\.set\(if \(onCi\) (\d+)", RETRY_CONFIG.read_text())
        self.assertEqual(int(max_retries.group(1)) + 1, MAX_ATTEMPTS)


class TestInfrastructureCause(unittest.TestCase):

    def test_sanitized_cause_goes_to_the_job_log_and_markdown_goes_to_the_summary(self):
        with tempfile.TemporaryDirectory() as root:
            failure = TESTKIT_429.replace("https://", "https://reader:dummy-token@")
            write_suite(root, "build-logic", [FAILED.format("smoke", escape(failure))], FRESH)
            summary = Path(root, "summary.md")
            summary.write_text("Existing summary\n")
            log = StringIO()
            with redirect_stdout(log):
                self.assertEqual(0, main(["report_retried_tests.py", root, STARTED, "--summary-file", str(summary)]))

            self.assertEqual("JUnit infrastructure cause: HTTP 429 from repo.maven.apache.org\n", log.getvalue())
            self.assertEqual("HTTP 429 from repo.maven.apache.org", classify_failure(log.getvalue()))
            self.assertTrue(summary.read_text().startswith("Existing summary\n### Tests that passed only after a retry"))

    def test_only_fresh_failed_suites_can_supply_a_cause(self):
        failed = FAILED.format("smoke", escape(TESTKIT_429))
        for suite_time, step_time in [
            ("2026-12-04T17:10:33.999Z", STARTED),
            ("", STARTED),
            ("2026-12-04T17:13:34", STARTED),
            ("not a timestamp", STARTED),
            (FRESH, ""),
        ]:
            with self.subTest(suite_time=suite_time, step_time=step_time), tempfile.TemporaryDirectory() as root:
                write_suite(root, "build-logic", [failed], suite_time)
                since = datetime.fromisoformat(step_time) if step_time else None
                self.assertIsNone(retried_tests(root, since).failure_cause)

    def test_recovered_test_and_unrecognized_failures_do_not_supply_a_cause(self):
        with tempfile.TemporaryDirectory() as root:
            write_suite(
                root,
                "build-logic",
                [FAILED.format("smoke", escape(TESTKIT_429)), PASSED.format("smoke"), FAILED.format("assertion", "")],
                FRESH,
            )
            self.assertIsNone(retried_tests(root, datetime.fromisoformat(STARTED)).failure_cause)

    def test_repository_status_outranks_a_cause_found_earlier(self):
        with tempfile.TemporaryDirectory() as root:
            write_suite(root, "a", [FAILED.format("dns", "java.net.UnknownHostException: foo.example")], FRESH)
            write_suite(root, "b", [FAILED.format("smoke", escape(TESTKIT_429))], FRESH)
            report = retried_tests(root, datetime.fromisoformat(STARTED))
            self.assertEqual("HTTP 429 from repo.maven.apache.org", report.failure_cause)

    def test_warns_when_the_test_start_time_is_missing(self):
        with tempfile.TemporaryDirectory() as root:
            write_suite(root, "build-logic", [FAILED.format("smoke", escape(TESTKIT_429))], FRESH)
            log = StringIO()
            with redirect_stdout(log):
                main(["report_retried_tests.py", root, "", "--summary-file", str(Path(root, "summary.md"))])
            self.assertTrue(log.getvalue().startswith("::warning::"))
            self.assertNotIn("JUnit infrastructure cause", log.getvalue())


class TestFormatReport(unittest.TestCase):

    def test_tells_no_retry_apart_from_no_xml(self):
        self.assertIn("No test passed after a retry.", format_report(Report(scanned=1)))
        self.assertIn("No JUnit XML found.", format_report(Report()))

    def test_names_what_was_not_checked(self):
        report = format_report(Report(cached=2, retries_off=["core/engine"]))
        self.assertIn("Not checked: core/engine has a failed test that was never retried", report)
        self.assertIn("Not checked: 2 suite(s) restored from the build cache.", report)

    def test_escapes_markdown_and_caps_rows(self):
        report = format_report(Report(rows=[("m", "a | List<T>", 1, "")] * 51, scanned=1))
        self.assertIn("a \\| List&lt;T&gt;", report)
        self.assertIn("1 more not shown", report)


if __name__ == "__main__":
    unittest.main()
