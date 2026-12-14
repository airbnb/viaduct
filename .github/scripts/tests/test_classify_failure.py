import sys
import unittest
from io import BytesIO, StringIO
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent.parent))

from classify_failure import JUNIT_CAUSE_PREFIX, SIGNATURES, UNRECOGNIZED, classify_failure, main

ONE_LOG_PER_SIGNATURE = [
    "Unable to download artifact(s): Failed to ListArtifacts\n",
    "Java setup process failed due to: Request timeout: /metadata/v1/zulu/packages/?os=linux_glibc\n",
    "java.net.UnknownHostException: services.gradle.org\n",
    "> Unable to connect to the child process 'Gradle Test Executor 4'.\n",
]
REPOSITORY_LOGS = [
    "> Could not GET 'https://repo.maven.apache.org/x.pom'. Received status code 429 from server\n",
    "> Could not GET 'https://[2001:db8::1]/x.pom'. Received status code 429 from server\n",
    "> Could not GET 'https://[not-an-ip/x.pom'. Received status code 429 from server\n",
]


class TestClassifyFailure(unittest.TestCase):

    def test_every_label_survives_the_junit_marker(self):
        matched = {i for log in ONE_LOG_PER_SIGNATURE for i, (pattern, _) in enumerate(SIGNATURES) if pattern.search(log)}
        self.assertEqual(set(range(len(SIGNATURES))), matched)
        for log in ONE_LOG_PER_SIGNATURE + REPOSITORY_LOGS:
            label = classify_failure(log)
            with self.subTest(label=label):
                self.assertNotEqual(UNRECOGNIZED, label)
                self.assertEqual(label, classify_failure(f"{JUNIT_CAUSE_PREFIX}{label}\n"))

    def test_repository_429_names_the_host(self):
        log = ("> Could not GET 'https://repo.maven.apache.org/maven2/com/google/guava/guava/31.0.1-jre/"
               "guava-31.0.1-jre.pom'. Received status code 429 from server: Too Many Requests\n")
        self.assertEqual("HTTP 429 from repo.maven.apache.org", classify_failure(log))

    def test_repository_403_names_the_host(self):
        log = ("> Could not GET 'https://repo.maven.apache.org/maven2/org/jetbrains/annotations/13.0/"
               "annotations-13.0.jar'. Received status code 403 from server: Forbidden\n")
        self.assertEqual("HTTP 403 from repo.maven.apache.org", classify_failure(log))

    def test_artifact_download(self):
        log = ('##[error]Unable to download artifact(s): Failed to ListArtifacts: Received non-retryable error: '
               'Failed request: (403) Forbidden: Error from intermediary with HTTP status code 403 "Forbidden"\n')
        self.assertEqual("GitHub artifact download failed", classify_failure(log))

    def test_azul_zulu_metadata_timeout(self):
        log = (
            "2026-12-03T17:44:40.3846254Z ##[error]Java setup process failed due to: Request timeout: "
            "/metadata/v1/zulu/packages/?os=linux_glibc&archive_type=tar.gz&java_package_type=jdk&"
            "javafx_bundled=false&crac_supported=false&arch=x64&release_status=ga&"
            "availability_types=ca&page=1&page_size=100"
        )
        self.assertEqual("Azul Zulu metadata timeout", classify_failure(log))

    def test_other_java_setup_timeout_is_unrecognized(self):
        log = "##[error]Java setup process failed due to: Request timeout: /other/packages/?os=linux_glibc"
        self.assertEqual(UNRECOGNIZED, classify_failure(log))

    def test_timestamped_junit_label_is_used_when_the_log_has_no_direct_cause(self):
        log = ("2026-12-04T17:14:30.5188138Z JdkSecurityPluginTest > smoke() FAILED\n"
               "2026-12-04T17:38:03.0000000Z JUnit infrastructure cause: HTTP 429 from repo.maven.apache.org\n")
        self.assertEqual("HTTP 429 from repo.maven.apache.org", classify_failure(log))
        self.assertEqual(UNRECOGNIZED, classify_failure(log, include_junit=False))

    def test_junit_marker_accepts_only_safe_known_labels(self):
        for text in ("plain private token", "HTTP 429 from user:token@mirror.example.com",
                     "HTTP 429 from mirror.example.com/secret", "DNS lookup failed for жжжж"):
            with self.subTest(text=text):
                self.assertEqual(UNRECOGNIZED, classify_failure(f"JUnit infrastructure cause: {text}\n"))

    def test_direct_signature_wins_over_junit_label(self):
        log = ("JUnit infrastructure cause: HTTP 429 from repo.maven.apache.org\n"
               "java.net.UnknownHostException: services.gradle.org\n")
        self.assertEqual("DNS lookup failed for services.gradle.org", classify_failure(log))

    def test_dns_names_the_host(self):
        log = '##[error]Exception in thread "main" java.net.UnknownHostException: services.gradle.org\n'
        self.assertEqual("DNS lookup failed for services.gradle.org", classify_failure(log))

    def test_test_executor_never_connected(self):
        log = "> Unable to connect to the child process 'Gradle Test Executor 4'.\n"
        self.assertEqual("Gradle Test Executor never connected", classify_failure(log))

    def test_worker_daemon_never_connected(self):
        log = "> Unable to connect to the child process 'Gradle Worker Daemon 1'.\n"
        self.assertEqual("Gradle Worker Daemon never connected", classify_failure(log))

    def test_test_failure_is_unrecognized(self):
        log = "> Task :core:shared:utils:test FAILED\nFooTest > bar FAILED\n"
        self.assertEqual(UNRECOGNIZED, classify_failure(log))

    def test_empty_log_is_unrecognized(self):
        self.assertEqual(UNRECOGNIZED, classify_failure(""))

    def test_ansi_and_crlf_are_ignored(self):
        log = "\x1b[31mjava.net.UnknownHostException: repo.example.org\x1b[0m\r\n"
        self.assertEqual("DNS lookup failed for repo.example.org", classify_failure(log))

    def test_unexpected_child_process_name_is_unrecognized(self):
        log = "> Unable to connect to the child process '@everyone [click](https://evil.example) 3'.\n"
        self.assertEqual(UNRECOGNIZED, classify_failure(log))

    def test_overlong_child_process_name_is_unrecognized(self):
        log = "> Unable to connect to the child process 'Gradle " + "A" * 2500 + "'.\n"
        self.assertEqual(UNRECOGNIZED, classify_failure(log))

    def test_repository_status_omits_url_credentials(self):
        log = ("> Could not GET 'https://user:token@mirror.example.com/x.pom'. "
               "Received status code 429 from server\n")
        self.assertEqual("HTTP 429 from mirror.example.com", classify_failure(log))

    def test_repository_status_omits_credentials_on_an_ipv6_host(self):
        log = ("> Could not GET 'https://reader:dummy-token@[2001:db8::1]/artifact.pom'. "
               "Received status code 429 from server\n")
        self.assertEqual("HTTP 429 from 2001:db8::1", classify_failure(log))

    def test_repository_status_keeps_the_port_out_of_the_host(self):
        log = "> Could not GET 'https://mirror.example.com:8443/x.pom'. Received status code 503 from server\n"
        self.assertEqual("HTTP 503 from mirror.example.com", classify_failure(log))

    def test_unparseable_repository_url_names_no_host(self):
        log = "> Could not GET 'https://[not-an-ip/x.pom'. Received status code 429 from server\n"
        self.assertEqual("HTTP 429 from a dependency repository", classify_failure(log))

    def test_repository_status_wins_over_an_earlier_signature(self):
        log = ("java.net.UnknownHostException: services.gradle.org\n"
               "> Could not GET 'https://repo.maven.apache.org/x.pom'. Received status code 502 from server\n")
        self.assertEqual("HTTP 502 from repo.maven.apache.org", classify_failure(log))

    def test_repository_status_wins_over_a_later_signature(self):
        log = ("> Could not GET 'https://plugins.gradle.org/m2/x.pom'. Received status code 502 from server\n"
               "> Unable to connect to the child process 'Gradle Test Executor 1'.\n")
        self.assertEqual("HTTP 502 from plugins.gradle.org", classify_failure(log))

    def test_main_reads_bytes_and_prints_the_label(self):
        stdin = type("Stdin", (), {"buffer": BytesIO(b"\xffjava.net.UnknownHostException: a.org\n")})()
        out = StringIO()
        sys.stdin, sys.stdout = stdin, out
        try:
            self.assertEqual(0, main())
        finally:
            sys.stdin, sys.stdout = sys.__stdin__, sys.__stdout__
        self.assertEqual("DNS lookup failed for a.org\n", out.getvalue())


if __name__ == "__main__":
    unittest.main()
