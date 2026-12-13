#!/usr/bin/env python3
"""Lists the tests that failed and then passed on a test-retry attempt, as Markdown.

Usage: report_retried_tests.py <dir> [<test-started-at>] [--summary-file <path>]

Scans <dir> for JUnit XML under build/test-results. Suites older than the test
step are skipped. With --summary-file, appends Markdown there and prints the
highest-priority infrastructure label among tests that failed every attempt in
a suite with a fresh timestamp.
"""

import argparse
import html
import os
import re
import sys
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from defusedxml import DefusedXmlException, ElementTree as ET

from classify_failure import JUNIT_CAUSE_PREFIX, UNRECOGNIZED, classify_failure

SEED = re.compile(r"Repeat this test by using seed (-?\d+)")
MAX_ROWS = 50
# maxRetries in build-logic/src/main/kotlin/conventions/test-retry.gradle.kts, plus the first attempt.
MAX_ATTEMPTS = 3


@dataclass
class Report:
    rows: list = field(default_factory=list)
    scanned: int = 0
    cached: int = 0
    retries_off: list = field(default_factory=list)
    failure_cause: str | None = None


def find_tasks(scan_dir):
    for dirpath, subdirs, filenames in os.walk(scan_dir):
        subdirs.sort()
        rel = os.path.relpath(dirpath, scan_dir).replace("\\", "/")
        reports = [os.path.join(dirpath, name) for name in sorted(filenames) if name.endswith(".xml")]
        if reports and "/build/test-results/" in f"/{rel}/":
            yield rel, reports


def outcome(case):
    if case.find("skipped") is not None:
        return "skipped", None
    for tag in ("failure", "error"):
        element = case.find(tag)
        if element is not None:
            return "failed", "\n".join((element.get("message") or "", element.text or ""))
    return "passed", None


def timestamp(value):
    try:
        parsed = datetime.fromisoformat(value)
    except ValueError:
        return None
    return parsed if parsed.tzinfo is not None else None


def retried_tests(scan_dir, since=None):
    report = Report()
    fresh_failures = []
    for rel, paths in find_tasks(scan_dir):
        directory = f"/{rel}".split("/build/")[0].strip("/") or "."
        attempts = {}
        for path in paths:
            try:
                suite = ET.parse(path).getroot()
            except (ET.ParseError, DefusedXmlException, OSError):
                continue
            started_at = timestamp(suite.get("timestamp", ""))
            fresh = since is not None and since.tzinfo is not None and started_at is not None
            if fresh and started_at < since:
                report.cached += 1
                continue
            report.scanned += 1
            for case in suite.iter("testcase"):
                key = (case.get("classname", ""), case.get("name", ""))
                status, text = outcome(case)
                attempts.setdefault(key, []).append((status, text, fresh))
        groups = []
        for key, outcomes in attempts.items():
            failures = [text for status, text, _ in outcomes if status == "failed"]
            statuses = {status for status, _, _ in outcomes}
            groups.append((key, failures, statuses))
            if statuses == {"failed"}:
                fresh_failures += [text for _, text, from_fresh_suite in outcomes if from_fresh_suite]
        # test-retry reruns every failed test unless maxFailures turned retries off for the whole task.
        if any(statuses == {"failed"} and len(failures) < MAX_ATTEMPTS for _, failures, statuses in groups):
            report.retries_off.append(directory)
            continue
        for (classname, name), failures, statuses in groups:
            # Same-name parameterized invocations share a key, so a group with an always-failing one is skipped.
            if failures and "passed" in statuses and len(failures) < MAX_ATTEMPTS:
                seed = next((m.group(1) for m in map(SEED.search, failures) if m), "")
                report.rows.append((directory, f"{classname} > {name}", len(failures), seed))
    report.rows.sort()
    cause = classify_failure("\n".join(fresh_failures), include_junit=False)
    report.failure_cause = None if cause == UNRECOGNIZED else cause
    return report


def cell(value):
    return html.escape(str(value), quote=False).replace("|", "\\|").replace("\n", " ")


def format_report(report):
    lines = ["### Tests that passed only after a retry", ""]
    if not report.scanned and not report.cached:
        return "\n".join(lines + ["No JUnit XML found.", ""])
    if not report.rows:
        lines += ["No test passed after a retry."]
    else:
        lines += [
            f"{len(report.rows)} test(s) failed at least once and then passed.",
            "",
            "| Directory | Test | Failed attempts | Seed |",
            "|---|---|---|---|",
        ]
        lines += [f"| {' | '.join(cell(v) for v in row)} |" for row in report.rows[:MAX_ROWS]]
        if len(report.rows) > MAX_ROWS:
            lines += ["", f"{len(report.rows) - MAX_ROWS} more not shown; see the JUnit XML artifact."]
    for directory in sorted(set(report.retries_off)):
        lines += ["", f"Not checked: {cell(directory)} has a failed test that was never retried, so retries were off."]
    if report.cached:
        lines += ["", f"Not checked: {report.cached} suite(s) restored from the build cache."]
    return "\n".join(lines + [""])


def main(argv):
    parser = argparse.ArgumentParser(description="Report retried tests and known infrastructure failures.")
    parser.add_argument("directory")
    parser.add_argument("started_at", nargs="?", default="")
    parser.add_argument("--summary-file", type=Path)
    args = parser.parse_args(argv[1:])
    since = timestamp(args.started_at)
    report = retried_tests(args.directory, since)
    if args.summary_file is None:
        print(format_report(report))
    else:
        if since is None:
            print(f"::warning::Test start time {args.started_at!r} is missing or has no UTC offset, "
                  "so cached results are not skipped and no infrastructure cause is reported")
        with args.summary_file.open("a", encoding="utf-8") as summary:
            print(format_report(report), file=summary)
        if report.failure_cause:
            print(f"{JUNIT_CAUSE_PREFIX}{report.failure_cause}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
