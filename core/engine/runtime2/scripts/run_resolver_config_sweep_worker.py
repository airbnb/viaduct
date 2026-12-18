#!/usr/bin/env python3
"""Run a worker's assigned resolver sweeps without a live supervisor connection."""

from __future__ import annotations

import argparse
import base64
import fcntl
import hashlib
import json
import os
import shlex
import signal
import subprocess
import sys
import threading
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

RUNNER = Path(__file__).resolve().with_name("run_resolver_config_sweep.py")


def now() -> str:
    return datetime.now(timezone.utc).isoformat()


def write_json_atomic(path: Path, payload: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(payload, indent=2, sort_keys=True) + "\n")
    temporary.replace(path)


def read_assignment(path: Path) -> dict[str, Any]:
    payload = json.loads(path.read_text())
    if not isinstance(payload, dict) or not isinstance(payload.get("tasks"), list):
        raise ValueError("Assignment must be an object with a tasks list")
    if not isinstance(payload.get("campaign_id"), str) or not isinstance(payload.get("worker"), str):
        raise ValueError("Assignment must include campaign_id and worker")
    keys: set[str] = set()
    for task in payload["tasks"]:
        if not isinstance(task, dict):
            raise ValueError("Assignment tasks must be objects")
        key = task.get("key")
        if not isinstance(key, str) or len(key) != 20 or key in keys:
            raise ValueError(f"Assignment has an invalid or duplicate task key: {key!r}")
        if not isinstance(task.get("manifest_relpath"), str):
            raise ValueError(f"Task {key} is missing manifest_relpath")
        if not isinstance(task.get("manifest_sha256"), str):
            raise ValueError(f"Task {key} is missing manifest_sha256")
        if not isinstance(task.get("suite"), str) or not isinstance(task.get("seed"), int):
            raise ValueError(f"Task {key} is missing suite or seed")
        keys.add(key)
    return payload


class WorkerLedger:
    """Serialize task claims and supervisor assignment updates with one disk lock."""

    def __init__(self, assignment_path: Path, state_path: Path):
        self.assignment_path = assignment_path.expanduser().resolve()
        self.state_path = state_path.expanduser().resolve()
        self.lock_path = self.assignment_path.with_suffix(self.assignment_path.suffix + ".lock")
        self.lock_path.parent.mkdir(parents=True, exist_ok=True)

    def locked(self):
        return _locked_file(self.lock_path)

    def load(self) -> tuple[dict[str, Any], dict[str, Any]]:
        assignment = read_assignment(self.assignment_path)
        state = json.loads(self.state_path.read_text()) if self.state_path.exists() else {
            "campaign_id": assignment["campaign_id"],
            "worker": assignment["worker"],
            "tasks": {},
            "updated_at": now(),
        }
        if state.get("campaign_id") != assignment["campaign_id"] or state.get("worker") != assignment["worker"]:
            raise ValueError("Worker state belongs to a different campaign or worker")
        if not isinstance(state.get("tasks"), dict):
            raise ValueError("Worker state tasks must be an object")
        return assignment, state

    def save_state(self, state: dict[str, Any]) -> None:
        state["updated_at"] = now()
        write_json_atomic(self.state_path, state)


class _locked_file:
    def __init__(self, path: Path):
        self.path = path
        self.file = None

    def __enter__(self):
        self.file = self.path.open("a+")
        fcntl.flock(self.file.fileno(), fcntl.LOCK_EX)
        return self.file

    def __exit__(self, exc_type, exc_value, traceback):
        assert self.file is not None
        fcntl.flock(self.file.fileno(), fcntl.LOCK_UN)
        self.file.close()


def update_assignment(assignment_path: Path, state_path: Path, encoded_assignment: str) -> None:
    new_assignment = json.loads(base64.b64decode(encoded_assignment, validate=True))
    if not isinstance(new_assignment, dict) or not isinstance(new_assignment.get("tasks"), list):
        raise ValueError("Replacement assignment must contain a tasks list")
    new_assignment = read_assignment_payload(new_assignment)
    ledger = WorkerLedger(assignment_path, state_path)
    with ledger.locked():
        if ledger.assignment_path.exists():
            current, state = ledger.load()
        else:
            current = new_assignment
            state = {
                "campaign_id": new_assignment["campaign_id"],
                "worker": new_assignment["worker"],
                "tasks": {},
                "updated_at": now(),
            }
        if (new_assignment.get("campaign_id"), new_assignment.get("worker")) != (
            current["campaign_id"], current["worker"]
        ):
            raise ValueError("Cannot change campaign or worker identity during assignment update")
        new_keys = {task["key"] for task in new_assignment["tasks"]}
        for task in current["tasks"]:
            if task["key"] in new_keys:
                continue
            status = state["tasks"].get(task["key"], {}).get("status", "queued")
            if status == "running":
                raise ValueError(f"Cannot reassign task {task['key']} while its state is {status}")
        for task in new_assignment["tasks"]:
            record = state["tasks"].get(task["key"])
            if record and record.get("status") == "reassigned":
                record.update({
                    "status": "queued",
                    "attempts": max(int(record.get("attempts", 0)), int(task.get("attempts", 0))),
                    "reassigned_at": None,
                    "retry_requested_at": task.get("retry_requested_at") or record.get("retry_requested_at"),
                })
            elif record is None:
                # A task rebalanced onto this worker mid-retry must keep the coordinator's retry stamp,
                # or the coordinator would discard this worker's result as predating the retry.
                state["tasks"][task["key"]] = {
                    "id": task.get("id"),
                    "status": "queued",
                    "attempts": int(task.get("attempts", 0)),
                    "retry_requested_at": task.get("retry_requested_at"),
                }
            elif record.get("status") == "needs_triage" and task.get("retry_requested_at") not in (
                None, record.get("retry_requested_at")
            ):
                # The coordinator replayed this task (--retry-needs-triage); without a reset the
                # worker would skip it and the next sync would mark it needs_triage again.
                record.update({
                    "status": "queued",
                    "attempts": max(int(record.get("attempts", 0)), int(task.get("attempts", 0))),
                    "retry_requested_at": task["retry_requested_at"],
                })
            elif record.get("status") == "queued":
                record["attempts"] = max(int(record.get("attempts", 0)), int(task.get("attempts", 0)))
                if task.get("retry_requested_at"):
                    record["retry_requested_at"] = task["retry_requested_at"]
        for task in current["tasks"]:
            if task["key"] not in new_keys:
                state["tasks"].setdefault(task["key"], {"id": task.get("id"), "attempts": 0})
                record = state["tasks"][task["key"]]
                if record.get("status") in {"queued", "reassigned"}:
                    record.update({"status": "reassigned", "reassigned_at": now()})
        write_json_atomic(ledger.assignment_path, new_assignment)
        ledger.save_state(state)


def read_assignment_payload(payload: dict[str, Any]) -> dict[str, Any]:
    # Validate with the same schema as on-disk assignments without writing an intermediate file.
    if not isinstance(payload.get("campaign_id"), str) or not isinstance(payload.get("worker"), str):
        raise ValueError("Assignment must include campaign_id and worker")
    keys: set[str] = set()
    for task in payload["tasks"]:
        if not isinstance(task, dict):
            raise ValueError("Assignment tasks must be objects")
        key = task.get("key")
        if not isinstance(key, str) or len(key) != 20 or key in keys:
            raise ValueError(f"Assignment has an invalid or duplicate task key: {key!r}")
        if not isinstance(task.get("manifest_relpath"), str) or not isinstance(task.get("manifest_sha256"), str):
            raise ValueError(f"Task {key} is missing its manifest identity")
        if not isinstance(task.get("suite"), str) or not isinstance(task.get("seed"), int):
            raise ValueError(f"Task {key} is missing suite or seed")
        keys.add(key)
    return payload


def claim_next(ledger: WorkerLedger) -> dict[str, Any] | None:
    with ledger.locked():
        assignment, state = ledger.load()
        # A replacement agent may inherit a runner child that survived an agent crash.
        # Let recover_running_tasks observe it before starting another task on this host.
        if any(record.get("status") == "running" for record in state["tasks"].values()):
            return None
        for task in assignment["tasks"]:
            record = state["tasks"].setdefault(
                task["key"],
                {
                    "id": task.get("id"),
                    "status": "queued",
                    "attempts": int(task.get("attempts", 0)),
                    "retry_requested_at": task.get("retry_requested_at"),
                },
            )
            if record.get("status") != "queued":
                continue
            record.update({
                "status": "running",
                "attempts": int(record.get("attempts", 0)) + 1,
                "started_at": now(),
                "id": task.get("id"),
                "suite": task["suite"],
                "seed": task["seed"],
                "manifest_relpath": task["manifest_relpath"],
                "manifest_sha256": task["manifest_sha256"],
                "retry_requested_at": task.get("retry_requested_at") or record.get("retry_requested_at"),
            })
            record.pop("finished_at", None)
            ledger.save_state(state)
            return {**task, "attempt": record["attempts"]}
    return None


def finish_task(ledger: WorkerLedger, task: dict[str, Any], result: dict[str, Any]) -> None:
    with ledger.locked():
        _, state = ledger.load()
        record = state["tasks"].setdefault(task["key"], {"id": task.get("id"), "attempts": task["attempt"]})
        record.update(result)
        record.pop("runner_pid", None)
        record["finished_at"] = now()
        ledger.save_state(state)


def execute_task(
    task: dict[str, Any],
    repo_root: Path,
    output_root: Path,
    options: dict[str, Any],
    stop: threading.Event,
    ledger: WorkerLedger,
) -> dict[str, Any]:
    manifest_path = (repo_root / task["manifest_relpath"]).resolve()
    if not manifest_path.is_file() or hashlib.sha256(manifest_path.read_bytes()).hexdigest() != task["manifest_sha256"]:
        return {"status": "needs_triage", "error": "Manifest missing or digest differs from assigned revision"}
    attempt_dir = output_root / "tasks" / task["key"] / f"attempt-{task['attempt']}"
    attempt_dir.mkdir(parents=True, exist_ok=True)
    log_path = attempt_dir / "worker.log"
    command = [
        sys.executable,
        str(RUNNER),
        str(manifest_path),
        "--repo-root", str(repo_root),
        "--seeds", str(task["seed"]),
        "--suite-id", task["suite"],
        "--output-dir", str(attempt_dir),
        "--min-free-gib", str(options["min_free_gib"]),
        "--max-load-per-cpu", str(options["max_load_per_cpu"]),
        "--resource-poll-seconds", str(options["resource_poll_seconds"]),
        "--sample-seconds", str(options["sample_seconds"]),
        "--test-timeout-seconds", str(options["test_timeout_seconds"]),
        *(["--runner-module", options["runner_module"]] if options.get("runner_module") else []),
    ]
    started = time.monotonic()
    with log_path.open("w") as log:
        log.write("command=" + shlex.join(command) + "\n\n")
        log.flush()
        process = subprocess.Popen(command, cwd=repo_root, stdout=log, stderr=subprocess.STDOUT)
        with ledger.locked():
            _, state = ledger.load()
            record = state["tasks"][task["key"]]
            record.update({
                "runner_pid": process.pid,
                "output_dir": str(attempt_dir),
                "task_state": str(attempt_dir / "task-state.json"),
                "log": str(attempt_dir / f"seed-{task['seed']}.log"),
                "worker_log": str(log_path),
            })
            ledger.save_state(state)
        while process.poll() is None:
            if stop.wait(1):
                process.terminate()
                try:
                    process.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
                return {"status": "interrupted", "error": "Worker stopped while task was running"}
    state_path = attempt_dir / "task-state.json"
    seed_log = attempt_dir / f"seed-{task['seed']}.log"
    runner_state: dict[str, Any] = {}
    if state_path.is_file():
        try:
            runner_state = json.loads(state_path.read_text())
        except json.JSONDecodeError:
            runner_state = {}
    seed_state = runner_state.get("tasks", {}).get(f"seed-{task['seed']}", {})
    status = seed_state.get("status")
    if process.returncode == 0 and status == "complete_with_candidate_failures":
        result_status = "complete_with_candidate_failures"
    elif process.returncode == 0 and status == "complete":
        result_status = "complete"
    else:
        result_status = "needs_triage"
    return {
        "status": result_status,
        "return_code": process.returncode,
        "error": None if result_status != "needs_triage" else "Per-seed runner did not complete cleanly",
        "candidate_failure_count": int(seed_state.get("candidate_failure_count", 0)),
        "candidate_failures": seed_state.get("candidate_failures", []),
        "resource_metrics": {
            key: seed_state[key]
            for key in (
                "starting_available_memory_bytes",
                "minimum_available_memory_bytes",
                "observed_memory_drop_bytes",
                "maximum_load_average_1m",
                "maximum_process_tree_rss_bytes",
            )
            if key in seed_state
        },
        "elapsed_seconds": round(time.monotonic() - started, 2),
        "output_dir": str(attempt_dir),
        "task_state": str(state_path),
        "log": str(seed_log),
        "worker_log": str(log_path),
    }


def recover_running_tasks(ledger: WorkerLedger) -> None:
    with ledger.locked():
        _, state = ledger.load()
        changed = False
        for record in state["tasks"].values():
            if record.get("status") != "running":
                continue
            task_state_path = Path(record.get("task_state", ""))
            seed_state: dict[str, Any] = {}
            if task_state_path.is_file():
                try:
                    runner_state = json.loads(task_state_path.read_text())
                    seed_state = runner_state.get("tasks", {}).get(f"seed-{record.get('seed')}", {})
                except (OSError, json.JSONDecodeError):
                    pass
            status = seed_state.get("status")
            if status in {"complete", "complete_with_candidate_failures"}:
                record.update({
                    "status": status,
                    "return_code": seed_state.get("return_code"),
                    "candidate_failure_count": seed_state.get("candidate_failure_count", 0),
                    "candidate_failures": seed_state.get("candidate_failures", []),
                    "resource_metrics": {
                        key: seed_state[key]
                        for key in (
                            "starting_available_memory_bytes",
                            "minimum_available_memory_bytes",
                            "observed_memory_drop_bytes",
                            "maximum_load_average_1m",
                            "maximum_process_tree_rss_bytes",
                        )
                        if key in seed_state
                    },
                    "finished_at": now(),
                })
                record.pop("runner_pid", None)
                record["recovered_at"] = now()
                changed = True
                continue
            pid = record.get("runner_pid")
            if isinstance(pid, int):
                try:
                    os.kill(pid, 0)
                    continue
                except ProcessLookupError:
                    pass
                except PermissionError:
                    continue
            record.update({"status": "queued", "last_status": "interrupted"})
            record.pop("runner_pid", None)
            record["recovered_at"] = now()
            changed = True
        if changed:
            ledger.save_state(state)


def worker_loop(args: argparse.Namespace) -> int:
    assignment_path = args.assignment_file.expanduser().resolve()
    state_path = args.state_file.expanduser().resolve() if args.state_file else assignment_path.with_name("worker-state.json")
    repo_root = args.repo_root.expanduser().resolve()
    output_root = args.output_dir.expanduser().resolve()
    if args.poll_seconds <= 0:
        raise ValueError("poll-seconds must be positive")
    ledger = WorkerLedger(assignment_path, state_path)
    with ledger.locked():
        assignment, state = ledger.load()
        previous_pid = state.get("pid")
        if isinstance(previous_pid, int) and previous_pid != os.getpid():
            try:
                os.kill(previous_pid, 0)
            except ProcessLookupError:
                pass
            except PermissionError:
                raise ValueError(f"Cannot verify existing worker process {previous_pid}")
            else:
                raise ValueError(f"Worker process {previous_pid} is already active for {assignment['worker']}")
        state["pid"] = os.getpid()
        state["status"] = "running"
        state["started_at"] = state.get("started_at", now())
        ledger.save_state(state)
    stop = threading.Event()
    signal.signal(signal.SIGTERM, lambda *_: stop.set())
    signal.signal(signal.SIGINT, lambda *_: stop.set())
    options = {
        "min_free_gib": args.min_free_gib,
        "max_load_per_cpu": args.max_load_per_cpu,
        "resource_poll_seconds": args.resource_poll_seconds,
        "sample_seconds": args.sample_seconds,
        "test_timeout_seconds": args.test_timeout_seconds,
        "runner_module": args.runner_module,
    }
    while not stop.is_set():
        recover_running_tasks(ledger)
        task = claim_next(ledger)
        if task is None:
            if not args.watch:
                break
            stop.wait(args.poll_seconds)
            continue
        result = execute_task(task, repo_root, output_root, options, stop, ledger)
        if result.get("status") == "interrupted":
            result["last_status"] = "interrupted"
            result["status"] = "queued"
        finish_task(ledger, task, result)
    with ledger.locked():
        _, state = ledger.load()
        state["status"] = "stopped" if stop.is_set() else "waiting_for_tasks" if args.watch else "complete"
        state["pid"] = None
        state["stopped_at"] = now()
        ledger.save_state(state)
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("run", "update-assignment"))
    parser.add_argument("assignment_file", type=Path)
    parser.add_argument("--repo-root", type=Path, required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--state-file", type=Path)
    parser.add_argument("--poll-seconds", type=float, default=5.0)
    parser.add_argument("--min-free-gib", type=float, default=1.0)
    parser.add_argument("--max-load-per-cpu", type=float, default=2.0)
    parser.add_argument("--resource-poll-seconds", type=int, default=30)
    parser.add_argument("--sample-seconds", type=int, default=15)
    parser.add_argument("--test-timeout-seconds", type=int, default=86400)
    parser.add_argument("--runner-module", help="Python file whose create_runner() builds the per-seed command, or `gradle`")
    parser.add_argument("--watch", action="store_true", help="Keep checking for supervisor assignment updates")
    parser.add_argument("--assignment-base64", help=argparse.SUPPRESS)
    args = parser.parse_args()
    if args.mode == "update-assignment":
        if not args.assignment_base64:
            raise ValueError("update-assignment requires --assignment-base64")
        state_path = args.state_file or args.assignment_file.with_name("worker-state.json")
        update_assignment(args.assignment_file, state_path, args.assignment_base64)
        print(f"updated assignment {args.assignment_file}")
        return 0
    return worker_loop(args)


if __name__ == "__main__":
    raise SystemExit(main())
