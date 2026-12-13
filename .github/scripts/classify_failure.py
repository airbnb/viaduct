#!/usr/bin/env python3
"""Names the known infrastructure failure, if any, in a GitHub Actions job log.

Reads a job log on stdin and prints one short label: the highest-priority known
signature present, or UNRECOGNIZED when none matches. Direct log signatures
take precedence over labels reported from JUnit, and repository HTTP statuses
take precedence among direct signatures.

Exit codes:
  0 - success, including when no signature matches
"""

import re
import sys
from urllib.parse import urlsplit

from extract_failed_tasks import plain_text

UNRECOGNIZED = "no known infrastructure cause"

REPOSITORY_STATUS = re.compile(r"Could not (?:GET|HEAD) '(https?://[^']+)'\. Received status code (\d{3})")
HOSTNAME = re.compile(r"[A-Za-z0-9_.:-]{1,253}")
DNS_HOST = r"[A-Za-z0-9_.-]{1,253}"
GRADLE_WORKER = r"Gradle [A-Za-z ]{1,40}?"
UNKNOWN_REPOSITORY = "a dependency repository"
ARTIFACT_DOWNLOAD_FAILURE = "GitHub artifact download failed"
AZUL_TIMEOUT = "Azul Zulu metadata timeout"
JUNIT_CAUSE_PREFIX = "JUnit infrastructure cause: "
JUNIT_CAUSE = re.compile(
    rf"^(?:\d{{4}}-\d{{2}}-\d{{2}}T[\d:.]+Z )?{re.escape(JUNIT_CAUSE_PREFIX)}"
    rf"(HTTP [0-9]{{3}} from (?:{HOSTNAME.pattern}|{UNKNOWN_REPOSITORY})"
    rf"|DNS lookup failed for {DNS_HOST}|{GRADLE_WORKER} never connected"
    rf"|{ARTIFACT_DOWNLOAD_FAILURE}|{AZUL_TIMEOUT})$",
    re.MULTILINE,
)

# Maintained by hand: add an entry, with a test from the real log line, for each new recurring infrastructure failure,
# and allow its label in JUNIT_CAUSE.
SIGNATURES = [
    (re.compile(r"Unable to download artifact\(s\)"), lambda m: ARTIFACT_DOWNLOAD_FAILURE),
    (
        re.compile(r"Java setup process failed due to: Request timeout: /metadata/v1/zulu/packages/\?"),
        lambda m: AZUL_TIMEOUT,
    ),
    (re.compile(rf"java\.net\.UnknownHostException: ({DNS_HOST})(?![\w.-])"), lambda m: f"DNS lookup failed for {m.group(1)}"),
    (
        re.compile(rf"Unable to connect to the child process '({GRADLE_WORKER})(?: \d+)?'"),
        lambda m: f"{m.group(1)} never connected",
    ),
]


def repository_host(url: str) -> str:
    # The label is posted publicly, so only a parsed hostname may reach it, never URL credentials.
    try:
        host = urlsplit(url).hostname
    except ValueError:
        host = None
    return host if host and HOSTNAME.fullmatch(host) else UNKNOWN_REPOSITORY


def classify_failure(log: str, *, include_junit: bool = True) -> str:
    plain = plain_text(log)
    match = REPOSITORY_STATUS.search(plain)
    if match:
        return f"HTTP {match.group(2)} from {repository_host(match.group(1))}"
    for pattern, label in SIGNATURES:
        match = pattern.search(plain)
        if match:
            return label(match)
    if include_junit:
        match = JUNIT_CAUSE.search(plain)
        if match:
            return match.group(1)
    return UNRECOGNIZED


def main():
    # Job logs carry arbitrary test output, which is not guaranteed to be valid UTF-8.
    log = sys.stdin.buffer.read().decode("utf-8", errors="replace")
    print(classify_failure(log))
    return 0


if __name__ == "__main__":
    sys.exit(main())
