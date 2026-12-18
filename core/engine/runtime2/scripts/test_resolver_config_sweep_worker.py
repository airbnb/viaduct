"""Run with `python3 -m unittest test_resolver_config_sweep_worker` from this directory."""

from __future__ import annotations

import base64
import json
import tempfile
import unittest
from pathlib import Path

import run_resolver_config_sweep_worker as worker

STAMP = "2026-12-14T00:00:00+00:00"


def task(key: str, retry_requested_at: str | None = None) -> dict:
    return {
        "key": key,
        "id": f"t-{key}",
        "group_id": "g",
        "manifest_relpath": "m.json",
        "manifest_sha256": "0" * 64,
        "suite": "s",
        "seed": 1,
        "attempts": 1,
        "retry_requested_at": retry_requested_at,
    }


def assign(assignment_path: Path, state_path: Path, tasks: list[dict]) -> None:
    payload = {"campaign_id": "c", "worker": "w", "tasks": tasks}
    encoded = base64.b64encode(json.dumps(payload).encode()).decode()
    worker.update_assignment(assignment_path, state_path, encoded)


class RetryStampTest(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.assignment = Path(directory.name) / "assignment.json"
        self.state = Path(directory.name) / "state.json"

    def stamps(self) -> dict:
        return {key: record.get("retry_requested_at") for key, record in json.loads(self.state.read_text())["tasks"].items()}

    def test_task_rebalanced_onto_a_worker_keeps_the_retry_stamp(self) -> None:
        key = "a" * 20
        assign(self.assignment, self.state, [task(key, STAMP)])
        self.assertEqual({key: STAMP}, self.stamps())

    def test_claiming_a_task_keeps_the_retry_stamp(self) -> None:
        key = "b" * 20
        assign(self.assignment, self.state, [task(key, STAMP)])
        claimed = worker.claim_next(worker.WorkerLedger(self.assignment, self.state))
        self.assertEqual(key, claimed["key"])
        self.assertEqual({key: STAMP}, self.stamps())

    def test_claim_creates_a_missing_record_with_the_retry_stamp(self) -> None:
        key = "c" * 20
        assign(self.assignment, self.state, [task(key, STAMP)])
        self.state.write_text(json.dumps({"campaign_id": "c", "worker": "w", "tasks": {}}))
        worker.claim_next(worker.WorkerLedger(self.assignment, self.state))
        self.assertEqual({key: STAMP}, self.stamps())

    def test_reassigned_task_returning_to_a_worker_gets_the_retry_stamp(self) -> None:
        key, other = "d" * 20, "e" * 20
        assign(self.assignment, self.state, [task(key), task(other)])
        assign(self.assignment, self.state, [task(other)])
        assign(self.assignment, self.state, [task(key, STAMP), task(other)])
        self.assertEqual(STAMP, self.stamps()[key])


if __name__ == "__main__":
    unittest.main()
