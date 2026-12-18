#!/usr/bin/env python3
"""Run a durable resolver-config sweep task pool with Huey and local or remote workers."""

from __future__ import annotations

import argparse
import base64
import fcntl
import hashlib
import json
import os
import re
import shlex
import signal
import subprocess
import sys
import threading
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from sweep_plugins import resolve_spec
from worker_transport import LocalTransport, WorkerTransport, load_transport

ID_PATTERN = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]*")
SWEEP_SCRIPT = Path(__file__).resolve().with_name("run_resolver_config_sweep.py")
WORKER_SCRIPT = Path(__file__).resolve().with_name("run_resolver_config_sweep_worker.py")
_TRANSPORT: WorkerTransport = LocalTransport()
_ACTIVE_PROCESSES: dict[str, subprocess.Popen] = {}
_ACTIVE_LOCK = threading.Lock()


def now() -> str:
    return datetime.now(timezone.utc).isoformat()


def write_json_atomic(path: Path, data: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(data, indent=2, sort_keys=True) + "\n")
    temporary.replace(path)


def parse_seed_spec(spec: str) -> list[int]:
    if not isinstance(spec, str) or not spec.strip():
        raise ValueError("Each task must provide a nonempty seed list")
    seeds: list[int] = []
    for token in spec.split(","):
        token = token.strip()
        if not token:
            raise ValueError("Seed list contains an empty item")
        if "-" in token:
            start_text, end_text = token.split("-", 1)
            start, end = int(start_text), int(end_text)
            if start < 0 or end < start:
                raise ValueError(f"Invalid seed range: {token}")
            seeds.extend(range(start, end + 1))
        else:
            seed = int(token)
            if seed < 0:
                raise ValueError(f"Seed must be nonnegative: {token}")
            seeds.append(seed)
    if len(seeds) != len(set(seeds)):
        raise ValueError("Seed list contains duplicates")
    return seeds


def repo_root() -> Path:
    return Path(
        subprocess.check_output(
            ["git", "rev-parse", "--show-toplevel"], cwd=SWEEP_SCRIPT.parent, text=True
        ).strip()
    )


def load_pool(pool_file: Path, root: Path) -> dict[str, dict[str, Any]]:
    payload = json.loads(pool_file.read_text())
    return load_pool_payload(payload, pool_file, root)


def load_pool_payload(payload: dict[str, Any], pool_file: Path, root: Path) -> dict[str, dict[str, Any]]:
    raw_tasks = payload.get("tasks")
    if not isinstance(raw_tasks, list):
        raise ValueError("Queue file must contain a tasks list")

    task_specs: dict[str, dict[str, Any]] = {}
    task_ids: set[str] = set()
    for index, raw_task in enumerate(raw_tasks):
        if not isinstance(raw_task, dict):
            raise ValueError(f"Task {index + 1} must be a JSON object")
        group_id, manifest_value, seed_spec = raw_task.get("id"), raw_task.get("manifest"), raw_task.get("seeds")
        if not isinstance(group_id, str) or not ID_PATTERN.fullmatch(group_id):
            raise ValueError(f"Task {index + 1} has an invalid id: {group_id!r}")
        if group_id in task_ids:
            raise ValueError(f"Duplicate task id in pool: {group_id}")
        if not isinstance(manifest_value, str) or not manifest_value.strip():
            raise ValueError(f"Task {group_id} must name a manifest")
        manifest_path = Path(manifest_value).expanduser()
        if not manifest_path.is_absolute():
            manifest_path = pool_file.parent / manifest_path
        manifest_path = manifest_path.resolve()
        if not manifest_path.is_file():
            raise ValueError(f"Manifest for task {group_id} does not exist: {manifest_path}")
        try:
            relative_manifest = manifest_path.relative_to(root)
        except ValueError as error:
            raise ValueError(f"Manifest must be inside the checkout: {manifest_path}") from error
        manifest_digest = hashlib.sha256(manifest_path.read_bytes()).hexdigest()
        manifest_data = json.loads(manifest_path.read_text())
        manifest_suite = manifest_data.get("suite")
        suite = raw_task.get("suite", manifest_suite)
        if not isinstance(suite, str) or not ID_PATTERN.fullmatch(suite):
            raise ValueError(f"Task {group_id} must provide a valid suite id")
        task_ids.add(group_id)
        for seed in parse_seed_spec(seed_spec):
            identity = f"{manifest_digest}:{suite}:{seed}"
            task_key = hashlib.sha256(identity.encode()).hexdigest()[:20]
            task_specs[task_key] = {
                "id": f"{group_id}-seed-{seed}",
                "key": task_key,
                "group_id": group_id,
                "manifest": str(manifest_path),
                "manifest_relpath": str(relative_manifest),
                "manifest_sha256": manifest_digest,
                "suite": suite,
                "seed": seed,
            }
    return task_specs


def add_task_to_pool(pool_file: Path, root: Path, task: dict[str, Any]) -> None:
    pool_file = pool_file.expanduser().resolve()
    lock_path = pool_file.with_suffix(pool_file.suffix + ".lock")
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    with lock_path.open("a+") as lock_file:
        fcntl.flock(lock_file.fileno(), fcntl.LOCK_EX)
        payload = json.loads(pool_file.read_text())
        raw_tasks = payload.get("tasks")
        if not isinstance(raw_tasks, list):
            raise ValueError("Queue file must contain a tasks list")
        if any(isinstance(item, dict) and item.get("id") == task.get("id") for item in raw_tasks):
            raise ValueError(f"Task id already exists in pool: {task.get('id')}")
        existing_keys = set(load_pool_payload(payload, pool_file, root))
        new_keys = set(load_pool_payload({"tasks": [task]}, pool_file, root))
        if existing_keys & new_keys:
            raise ValueError("Task manifest/suite/seed combination already exists in pool")
        updated = {**payload, "tasks": [*raw_tasks, task]}
        load_pool_payload(updated, pool_file, root)
        write_json_atomic(pool_file, updated)


def load_worker_pool_from_payload(payload: dict[str, Any]) -> list[dict[str, str]]:
    raw_workers = payload.get("workers")
    if not isinstance(raw_workers, list):
        raise ValueError("Worker file must contain a workers list")
    workers: list[dict[str, str]] = []
    names: set[str] = set()
    for index, raw_worker in enumerate(raw_workers):
        if not isinstance(raw_worker, dict):
            raise ValueError(f"Worker {index + 1} must be a JSON object")
        name, checkout = raw_worker.get("name"), raw_worker.get("checkout")
        if not isinstance(name, str) or not ID_PATTERN.fullmatch(name):
            raise ValueError(f"Worker {index + 1} has an invalid name: {name!r}")
        if name in names:
            raise ValueError(f"Duplicate worker in file: {name}")
        if not isinstance(checkout, str) or not Path(checkout).is_absolute():
            raise ValueError(f"Worker {name} checkout must be an absolute path")
        names.add(name)
        workers.append({"name": name, "checkout": checkout})
    return workers


def load_worker_pool(worker_file: Path) -> list[dict[str, str]]:
    worker_file = worker_file.expanduser().resolve()
    if not worker_file.exists():
        return []
    return load_worker_pool_from_payload(json.loads(worker_file.read_text()))


def add_worker_to_file(worker_file: Path, name: str, checkout: str) -> None:
    if not ID_PATTERN.fullmatch(name):
        raise ValueError(f"Invalid worker name: {name!r}")
    if not Path(checkout).is_absolute():
        raise ValueError("Worker checkout must be an absolute path")
    worker_file = worker_file.expanduser().resolve()
    lock_path = worker_file.with_suffix(worker_file.suffix + ".lock")
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    with lock_path.open("a+") as lock_file:
        fcntl.flock(lock_file.fileno(), fcntl.LOCK_EX)
        payload = json.loads(worker_file.read_text()) if worker_file.exists() else {"workers": []}
        workers = payload.get("workers")
        if not isinstance(workers, list):
            raise ValueError("Worker file must contain a workers list")
        existing = next((item for item in workers if isinstance(item, dict) and item.get("name") == name), None)
        if existing:
            if existing.get("checkout") == checkout:
                return
            raise ValueError(f"Worker {name} is already registered with a different checkout")
        updated = {**payload, "workers": [*workers, {"name": name, "checkout": checkout}]}
        load_worker_pool_from_payload(updated)
        write_json_atomic(worker_file, updated)


def parse_worker_roots(values: list[str]) -> dict[str, str]:
    roots: dict[str, str] = {}
    for value in values:
        name, separator, path = value.partition("=")
        if not separator or not name or not path:
            raise ValueError("Worker roots must use NAME=/absolute/path/to/checkout")
        if name in roots:
            raise ValueError(f"Duplicate checkout root for worker {name}")
        if not Path(path).is_absolute():
            raise ValueError(f"Worker checkout root must be absolute: {path}")
        roots[name] = path
    return roots


def worker_watchdog(
    worker: dict[str, Any],
    stop_event: threading.Event,
    wake_event: threading.Event,
    busy_workers: set[str],
    worker_lock: threading.Lock,
    statuses: dict[str, dict[str, Any]],
    health_interval_seconds: float,
) -> None:
    failures = 0
    while not stop_event.is_set():
        with worker_lock:
            busy = worker["name"] in busy_workers
            status = statuses.get(worker["name"])
            force_restart = bool(status and status.get("restart_required"))
            if not busy and status is not None:
                status["healthy"] = False
                status["detail"] = "health check in progress"
        if busy:
            wake_event.wait(health_interval_seconds)
            wake_event.clear()
            continue
        healthy, detail = _TRANSPORT.recover(worker, force_restart=force_restart)
        failures = 0 if healthy else failures + 1
        with worker_lock:
            statuses[worker["name"]] = {
                "healthy": healthy,
                "checked_at": now(),
                "detail": detail,
                "consecutive_failures": failures,
                "restart_required": force_restart and not healthy,
            }
        delay = health_interval_seconds if healthy else min(health_interval_seconds * (2 ** min(failures, 5)), 300)
        wake_event.wait(delay)
        wake_event.clear()


def local_memory_bytes() -> int:
    meminfo = Path("/proc/meminfo")
    if meminfo.is_file():
        match = re.search(r"^MemAvailable:\s+(\d+)\s+kB$", meminfo.read_text(), re.MULTILINE)
        if match:
            return int(match.group(1)) * 1024
    if shutil_which("vm_stat"):
        output = subprocess.run(["vm_stat"], check=True, capture_output=True, text=True).stdout
        page_match = re.search(r"page size of (\d+) bytes", output)
        page_size = int(page_match.group(1)) if page_match else 16384
        available = 0
        for label in ("Pages free", "Pages inactive", "Pages speculative", "Pages purgeable"):
            match = re.search(rf"^{re.escape(label)}:\s+(\d+)", output, re.MULTILINE)
            if match:
                available += int(match.group(1))
        return available * page_size
    return os.sysconf("SC_AVPHYS_PAGES") * os.sysconf("SC_PAGE_SIZE")


def shutil_which(command: str) -> str | None:
    from shutil import which

    return which(command)


def load_average() -> float:
    try:
        return os.getloadavg()[0]
    except (AttributeError, OSError):
        return 0.0


def classify_failure(output: str) -> str:
    lowered = output.lower()
    if any(marker in lowered for marker in ("outofmemoryerror", "java heap space", "memoryerror", "unable to create native thread")):
        return "resource_failure_suspected"
    if any(marker in lowered for marker in ("stackoverflowerror", "fanout", "fan-out", "resolver invocation limit", "recursive resolver")):
        return "fanout_suspected"
    return "needs_triage"


def terminate_process(process: subprocess.Popen) -> None:
    try:
        os.killpg(process.pid, signal.SIGTERM)
        process.wait(timeout=20)
    except (ProcessLookupError, subprocess.TimeoutExpired):
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        process.wait()


def run_subprocess(command: list[str], cwd: Path | None, log_path: Path, task_id: str) -> int:
    log_path.parent.mkdir(parents=True, exist_ok=True)
    with log_path.open("w") as log:
        log.write("command=" + shlex.join(command) + "\n\n")
        log.flush()
        process = subprocess.Popen(
            command,
            cwd=cwd,
            stdout=log,
            stderr=subprocess.STDOUT,
            start_new_session=True,
        )
        with _ACTIVE_LOCK:
            _ACTIVE_PROCESSES[task_id] = process
        try:
            return process.wait()
        finally:
            with _ACTIVE_LOCK:
                _ACTIVE_PROCESSES.pop(task_id, None)


def runner_module_args(options: dict[str, Any], checkout: Path) -> list[str]:
    """The runner module is addressed relative to the repository so every worker finds its own copy."""
    spec = options.get("runner_module_spec")
    if not spec:
        return []
    return ["--runner-module", spec if spec == "gradle" else str(checkout / spec)]


def local_command(payload: dict[str, Any]) -> list[str]:
    options = payload["options"]
    task = payload["task"]
    output_dir = Path(payload["output_dir"])
    return [
        sys.executable,
        str(SWEEP_SCRIPT),
        task["manifest"],
        "--repo-root",
        options["repo_root"],
        "--seeds",
        str(task["seed"]),
        "--suite-id",
        task["suite"],
        "--output-dir",
        str(output_dir),
        "--min-free-gib",
        str(options["min_free_gib"]),
        "--max-load-per-cpu",
        str(options["max_load_per_cpu"]),
        "--resource-poll-seconds",
        str(options["resource_poll_seconds"]),
        "--sample-seconds",
        str(options["sample_seconds"]),
        "--test-timeout-seconds",
        str(options["test_timeout_seconds"]),
        *runner_module_args(options, Path(options["repo_root"])),
    ]


def remote_command(payload: dict[str, Any]) -> list[str]:
    task = payload["task"]
    worker = payload["worker"]
    options = payload["options"]
    remote_root = Path(worker["checkout"])
    remote_script = remote_root / Path(SWEEP_SCRIPT.relative_to(Path(options["repo_root"])))
    remote_manifest = remote_root / task["manifest_relpath"]
    remote_output = payload["output_dir"]
    runner = [
        "python3",
        str(remote_script),
        str(remote_manifest),
        "--repo-root",
        str(remote_root),
        "--seeds",
        str(task["seed"]),
        "--suite-id",
        task["suite"],
        "--output-dir",
        str(remote_output),
        "--min-free-gib",
        str(options["min_free_gib"]),
        "--max-load-per-cpu",
        str(options["max_load_per_cpu"]),
        "--resource-poll-seconds",
        str(options["resource_poll_seconds"]),
        "--sample-seconds",
        str(options["sample_seconds"]),
        "--test-timeout-seconds",
        str(options["test_timeout_seconds"]),
        *runner_module_args(options, remote_root),
    ]
    revision_check = (
        f"test \"$(git -C {shlex.quote(str(remote_root))} rev-parse HEAD)\" = "
        f"{shlex.quote(options['git_revision'])}"
    )
    shell_command = (
        f"{revision_check} && test -f {shlex.quote(str(remote_script))} && "
        f"test -f {shlex.quote(str(remote_manifest))} && {shlex.join(runner)}"
    )
    return _TRANSPORT.command(worker, shell_command)


def fetch_remote_file(worker: dict[str, Any], path: str, destination: Path) -> bool:
    contents = _TRANSPORT.read_file(worker, path)
    if contents is None:
        return False
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(contents)
    return True


def autonomous_assignment_payload(
    campaign_id: str,
    worker_name: str,
    task_keys: list[str],
    records: dict[str, dict[str, Any]],
) -> dict[str, Any]:
    tasks = []
    for key in task_keys:
        record = records.get(key)
        if not record or record.get("status") not in {"queued", "running", "interrupted"}:
            continue
        tasks.append({
            "key": key,
            "id": record["id"],
            "group_id": record["group_id"],
            "manifest_relpath": record["manifest_relpath"],
            "manifest_sha256": record["manifest_sha256"],
            "suite": record["suite"],
            "seed": record["seed"],
            "attempts": int(record.get("attempts", 0)),
            "retry_requested_at": record.get("retry_requested_at"),
        })
    return {"campaign_id": campaign_id, "worker": worker_name, "tasks": tasks}


def remote_worker_dir(worker: dict[str, Any], campaign_id: str) -> str:
    checkout = Path(worker["checkout"])
    return str(checkout.parent / ".resolver-config-sweep-workers" / campaign_id / worker["name"])


def ensure_autonomous_worker(
    worker: dict[str, Any],
    assignment: dict[str, Any],
    options: dict[str, Any],
    campaign_id: str,
    remote_dir: str,
    watch: bool,
    timeout_seconds: int = 120,
) -> tuple[bool, str]:
    remote_root = Path(worker["checkout"])
    relative_script = WORKER_SCRIPT.relative_to(Path(options["repo_root"]))
    remote_script = remote_root / relative_script
    remote_runner = remote_root / Path(SWEEP_SCRIPT.relative_to(Path(options["repo_root"])))
    encoded_assignment = base64.b64encode(json.dumps(assignment, separators=(",", ":")).encode()).decode()
    assignment_path = f"{remote_dir}/assignment.json"
    state_path = f"{remote_dir}/worker-state.json"
    pid_path = f"{remote_dir}/worker.pid"
    log_path = f"{remote_dir}/worker-agent.log"
    agent_command = shlex.join([
        "python3", str(remote_script), "run", assignment_path,
        "--repo-root", str(remote_root), "--output-dir", f"{remote_dir}/output",
        "--state-file", state_path,
        "--min-free-gib", str(options["min_free_gib"]),
        "--max-load-per-cpu", str(options["max_load_per_cpu"]),
        "--resource-poll-seconds", str(options["resource_poll_seconds"]),
        "--sample-seconds", str(options["sample_seconds"]),
        "--test-timeout-seconds", str(options["test_timeout_seconds"]),
        *runner_module_args(options, remote_root),
        *(["--watch"] if watch else []),
    ])
    pid_is_agent = (
        f"[ -s {shlex.quote(pid_path)} ] && kill -0 \"$(cat {shlex.quote(pid_path)})\" 2>/dev/null "
        f"&& ps -p \"$(cat {shlex.quote(pid_path)})\" -o command= | grep -F {shlex.quote(str(remote_script))} >/dev/null"
    )
    shell_command = " && ".join([
            f"test \"$(git -C {shlex.quote(str(remote_root))} rev-parse HEAD)\" = {shlex.quote(options['git_revision'])}",
            f"test -f {shlex.quote(str(remote_script))}",
            f"test -f {shlex.quote(str(remote_runner))}",
            f"mkdir -p {shlex.quote(remote_dir)}",
            shlex.join([
                "python3", str(remote_script), "update-assignment", assignment_path,
                "--repo-root", str(remote_root), "--output-dir", f"{remote_dir}/output",
                "--state-file", state_path, "--assignment-base64", encoded_assignment,
            ]),
            f"if {pid_is_agent}; then true; else nohup {agent_command} > {shlex.quote(log_path)} "
            f"2>&1 < /dev/null & echo $! > {shlex.quote(pid_path)}; fi",
        ])
    try:
        completed = _TRANSPORT.run(worker, shell_command, timeout_seconds)
    except (OSError, subprocess.TimeoutExpired) as error:
        return False, str(error)
    detail = completed.stderr.strip() or completed.stdout.strip()
    return completed.returncode == 0, detail


def sync_autonomous_worker_state(
    worker: dict[str, Any],
    remote_dir: str,
    cache_dir: Path,
    state: dict[str, Any],
) -> bool:
    name = worker["name"]
    cache_path = cache_dir / f"{name}-worker-state.json"
    if not fetch_remote_file(worker, f"{remote_dir}/worker-state.json", cache_path):
        return False
    try:
        worker_state = json.loads(cache_path.read_text())
    except json.JSONDecodeError:
        return False
    state.setdefault("worker_agent_states", {})[name] = {
        "status": worker_state.get("status"),
        "pid": worker_state.get("pid"),
        "updated_at": worker_state.get("updated_at"),
    }
    for task_key, result in worker_state.get("tasks", {}).items():
        record = state["tasks"].get(task_key)
        if record is None:
            continue
        if record.get("worker") not in (None, name):
            continue
        worker_status = result.get("status")
        if worker_status == "reassigned":
            record.update({"status": "queued", "worker": None})
            continue
        if worker_status not in {"queued", "running", "complete", "complete_with_candidate_failures", "needs_triage"}:
            continue
        if record.get("status") in {"complete", "complete_with_candidate_failures", "needs_triage"} and worker_status in {"queued", "running"}:
            continue
        retry_requested_at = record.get("retry_requested_at")
        if (
            record.get("status") == "queued"
            and retry_requested_at
            and worker_status in {"complete", "complete_with_candidate_failures", "needs_triage"}
            and result.get("retry_requested_at") != retry_requested_at
        ):
            # The worker's journal predates this retry request; keep the queued record so the
            # next assignment publishes the retry instead of reverting to the old result.
            continue
        record.update({
            "status": worker_status,
            "worker": name,
            "attempts": max(int(record.get("attempts", 0)), int(result.get("attempts", 0))),
        })
        for key in (
            "started_at", "finished_at", "return_code", "error", "candidate_failure_count",
            "candidate_failures", "resource_metrics", "elapsed_seconds", "output_dir",
        ):
            if key in result:
                record[key] = result[key]
        artifact_attempt = int(result.get("attempts", 0))
        if worker_status in {"complete", "complete_with_candidate_failures", "needs_triage"} and artifact_attempt:
            artifact_dir = cache_dir.parent / "tasks" / task_key / f"worker-attempt-{artifact_attempt}"
            remote_artifacts = {
                "task_state": artifact_dir / "remote-task-state.json",
                "log": artifact_dir / "remote-seed.log",
                "worker_log": artifact_dir / "worker.log",
            }
            fetched = True
            for field, destination in remote_artifacts.items():
                remote_path = result.get(field)
                if remote_path and not destination.is_file():
                    fetched = fetch_remote_file(worker, remote_path, destination) and fetched
            if fetched and remote_artifacts["log"].is_file():
                record["log"] = str(remote_artifacts["log"])
                record["local_artifacts_fetched"] = artifact_attempt
                if worker_status == "needs_triage":
                    record["failure_class"] = classify_failure(
                        remote_artifacts["log"].read_text(errors="replace")
                    )
    return True


def run_autonomous_campaign(
    args: argparse.Namespace,
    pool_file: Path,
    output_dir: Path,
    state_path: Path,
    state: dict[str, Any],
    root: Path,
    workers: list[dict[str, Any]],
    worker_file: Path | None,
    options: dict[str, Any],
    campaign_id: str,
) -> int:
    if not workers:
        raise ValueError("Autonomous campaigns require at least one worker")
    assignments = state.setdefault("worker_assignments", {worker["name"]: [] for worker in workers})
    for worker in workers:
        assignments.setdefault(worker["name"], [])
    for task_key, record in state["tasks"].items():
        owner = record.get("worker")
        if owner in assignments and record.get("status") in {"queued", "running", "interrupted"}:
            if task_key not in assignments[owner]:
                assignments[owner].append(task_key)
    remote_dirs = {worker["name"]: remote_worker_dir(worker, campaign_id) for worker in workers}
    assignment_hashes: dict[str, str] = state.setdefault("worker_assignment_hashes", {})
    last_worker_check: dict[str, float] = {}
    last_connectivity_check: dict[str, float] = {}
    worker_reachability: dict[str, bool] = {}
    cache_dir = output_dir / "worker-state-cache"
    cache_dir.mkdir(parents=True, exist_ok=True)

    def assigned_payload(worker: dict[str, Any]) -> dict[str, Any]:
        return autonomous_assignment_payload(campaign_id, worker["name"], assignments[worker["name"]], state["tasks"])

    def publish(worker: dict[str, Any]) -> bool:
        name = worker["name"]
        payload = assigned_payload(worker)
        payload_json = json.dumps(payload, sort_keys=True)
        payload_hash = hashlib.sha256(payload_json.encode()).hexdigest()
        if assignment_hashes.get(name) == payload_hash:
            return True
        assignment_path = output_dir / "worker-assignments" / f"{name}.json"
        write_json_atomic(assignment_path, payload)
        reachable, detail = ensure_autonomous_worker(
            worker, payload, options, campaign_id, remote_dirs[name], args.watch
        )
        if reachable:
            assignment_hashes[name] = payload_hash
            last_worker_check[name] = time.time()
        else:
            print(f"worker assignment pending for {name}: {detail}", flush=True)
        return reachable

    def start_or_refresh(worker: dict[str, Any]) -> bool:
        name = worker["name"]
        payload = assigned_payload(worker)
        payload_json = json.dumps(payload, sort_keys=True)
        payload_hash = hashlib.sha256(payload_json.encode()).hexdigest()
        if assignment_hashes.get(name) != payload_hash:
            return publish(worker)
        if time.time() - last_worker_check.get(name, 0.0) < args.worker_health_interval_seconds:
            return True
        # Re-run the idempotent start command periodically so a dead worker agent is restarted.
        last_worker_check[name] = time.time()
        return ensure_autonomous_worker(worker, payload, options, campaign_id, remote_dirs[name], args.watch)

    try:
        while True:
            changed = False
            if worker_file:
                known = {worker["name"] for worker in workers}
                for configured in load_worker_pool(worker_file):
                    if configured["name"] not in known:
                        worker = {
                            "name": configured["name"],
                            "kind": "remote",
                            "checkout": configured["checkout"],
                        }
                        workers.append(worker)
                        assignments[worker["name"]] = []
                        remote_dirs[worker["name"]] = remote_worker_dir(worker, campaign_id)
                        known.add(worker["name"])
                        changed = True
            pool = load_pool(pool_file, root)
            for task_key, task in pool.items():
                existing = state["tasks"].get(task_key)
                if existing is None:
                    state["tasks"][task_key] = {**task, "status": "queued", "attempts": 0, "created_at": now()}
                    changed = True
                elif existing.get("manifest_sha256") != task["manifest_sha256"]:
                    raise ValueError(f"Task identity collision for {task['id']}")

            reachable_workers: set[str] = set()
            worker_states: dict[str, dict[str, Any]] = {}
            for worker in workers:
                name = worker["name"]
                if time.time() - last_connectivity_check.get(name, 0.0) >= args.worker_health_interval_seconds:
                    healthy, _ = _TRANSPORT.probe(worker)
                    if not healthy:
                        connected, _ = _TRANSPORT.connect(worker)
                        healthy = connected and _TRANSPORT.probe(worker)[0]
                    worker_reachability[name] = healthy
                    last_connectivity_check[name] = time.time()
                healthy = worker_reachability.get(name, False)
                if not healthy:
                    continue
                reachable_workers.add(name)
                if sync_autonomous_worker_state(worker, remote_dirs[name], cache_dir, state):
                    cached = cache_dir / f"{name}-worker-state.json"
                    worker_states[name] = json.loads(cached.read_text())

            # Completed tasks leave the assignment list; the worker journal remains the result record.
            for name, task_keys in assignments.items():
                assignments[name] = [
                    key for key in task_keys
                    if state["tasks"].get(key, {}).get("status") in {"queued", "running", "interrupted"}
                ]

            # Put newly discovered tasks on the currently least-loaded connected worker.
            for task_key, record in state["tasks"].items():
                if record.get("status") not in {"queued", "interrupted"} or record.get("worker"):
                    continue
                eligible = [worker for worker in workers if worker["name"] in reachable_workers]
                if not eligible:
                    continue
                worker = min(
                    eligible,
                    key=lambda item: sum(
                        state["tasks"].get(key, {}).get("status") in {"queued", "running", "interrupted"}
                        for key in assignments[item["name"]]
                    ),
                )
                assignments[worker["name"]].append(task_key)
                record["worker"] = worker["name"]
                record["status"] = "queued"
                changed = True

            # Rebalance one confirmed-unstarted task at a time. The worker-side file lock
            # makes claiming and removing a task mutually exclusive.
            if len(reachable_workers) > 1:
                loads = {
                    name: sum(
                        state["tasks"].get(key, {}).get("status") in {"queued", "running", "interrupted"}
                        for key in assignments[name]
                    )
                    for name in reachable_workers
                }
                source_name = max(loads, key=loads.get)
                target_name = min(loads, key=loads.get)
                if loads[source_name] - loads[target_name] > 1:
                    source_state = worker_states.get(source_name, {}).get("tasks", {})
                    candidate = next((
                        key for key in assignments[source_name]
                        if state["tasks"].get(key, {}).get("status") == "queued"
                        and source_state.get(key, {}).get("status", "queued") == "queued"
                    ), None)
                    if candidate is not None:
                        source = next(worker for worker in workers if worker["name"] == source_name)
                        target = next(worker for worker in workers if worker["name"] == target_name)
                        source_keys = [key for key in assignments[source_name] if key != candidate]
                        source_payload = autonomous_assignment_payload(campaign_id, source_name, source_keys, state["tasks"])
                        removed, _ = ensure_autonomous_worker(
                            source, source_payload, options, campaign_id, remote_dirs[source_name], args.watch
                        )
                        if removed:
                            assignments[source_name] = source_keys
                            assignments[target_name].append(candidate)
                            state["tasks"][candidate]["worker"] = target_name
                            assignment_hashes.pop(target_name, None)
                            assignment_hashes[source_name] = hashlib.sha256(
                                json.dumps(source_payload, sort_keys=True).encode()
                            ).hexdigest()
                            write_json_atomic(state_path, state)
                            changed = True

            # Persist task ownership before any remote worker receives the assignment.
            write_json_atomic(state_path, state)
            for worker in workers:
                if worker["name"] in reachable_workers:
                    start_or_refresh(worker)
            unfinished = any(
                record.get("status") in {"queued", "running", "interrupted"}
                for record in state["tasks"].values()
            )
            state["status"] = "running" if unfinished else "waiting_for_tasks" if args.watch else "complete"
            state["worker_assignments"] = assignments
            write_json_atomic(state_path, state)
            if not unfinished and not args.watch:
                break
            time.sleep(args.poll_seconds)
    except KeyboardInterrupt:
        state["status"] = "interrupted"
        state["interrupted_at"] = now()
        write_json_atomic(state_path, state)
        print(f"supervisor disconnected; worker agents continue autonomously: {output_dir}", flush=True)
        return 130

    if not args.watch:
        state["finished_at"] = now()
        triage = [record["id"] for record in state["tasks"].values() if record.get("status") == "needs_triage"]
        state["status"] = "complete_with_triage" if triage else "complete"
    state["summaries"] = write_summaries(state, output_dir)
    write_json_atomic(state_path, state)
    return 0


def execute_task(payload: dict[str, Any]) -> dict[str, Any]:
    task = payload["task"]
    worker = payload["worker"]
    options = payload["options"]
    output_dir = Path(payload["output_dir"])
    log_path = Path(payload["log_path"])
    started = time.monotonic()
    result_log_path = log_path
    try:
        state_fetched = True
        log_fetched = True
        if worker["kind"] == "local":
            command = local_command(payload)
            return_code = run_subprocess(command, Path(options["repo_root"]), log_path, task["id"])
            state_path = output_dir / "task-state.json"
            result_log_path = output_dir / f"seed-{task['seed']}.log"
        else:
            command = remote_command(payload)
            return_code = run_subprocess(command, None, log_path, task["id"])
            remote_state_path = f"{payload['output_dir']}/task-state.json"
            state_path = Path(payload["local_artifact_dir"]) / "remote-task-state.json"
            state_fetched = fetch_remote_file(worker, remote_state_path, state_path)
            remote_log_path = f"{payload['output_dir']}/seed-{task['seed']}.log"
            result_log_path = Path(payload["local_artifact_dir"]) / "remote-seed.log"
            log_fetched = fetch_remote_file(worker, remote_log_path, result_log_path)
        runner_state: dict[str, Any] = {}
        if state_path.is_file():
            try:
                runner_state = json.loads(state_path.read_text())
            except json.JSONDecodeError:
                runner_state = {}
        seed_state = runner_state.get("tasks", {}).get(f"seed-{task['seed']}", {})
        output = "\n".join(
            path.read_text(errors="replace")
            for path in (result_log_path, log_path)
            if path.is_file()
        )
        candidate_failures = seed_state.get("candidate_failures", [])
        worker_unavailable = worker["kind"] == "remote" and (
            _TRANSPORT.is_transport_failure(output, return_code)
            or (return_code == 0 and (not state_fetched or not log_fetched))
        )
        missing_result = return_code == 0 and (
            not seed_state
            or not result_log_path.is_file()
            or result_log_path.stat().st_size == 0
            or (worker["kind"] == "remote" and (not state_fetched or not log_fetched))
        )
        status = "complete" if return_code == 0 and not missing_result else "needs_triage"
        if worker_unavailable:
            status = "worker_unavailable"
        if return_code == 0 and candidate_failures and not worker_unavailable:
            status = "complete_with_candidate_failures"
        if missing_result and not worker_unavailable:
            status = "needs_triage"
        return {
            "task_key": task["key"],
            "task_id": task["id"],
            "suite": task["suite"],
            "seed": task["seed"],
            "worker": worker["name"],
            "status": status,
            "failure_class": (
                "worker_unavailable"
                if worker_unavailable
                else
                "missing_result_artifacts"
                if missing_result
                else None if return_code == 0 else classify_failure(output)
            ),
            "error": (
                f"Remote worker dispatch failed with exit code {return_code}"
                if worker_unavailable
                else
                "Runner exited successfully but did not produce a nonempty seed log and task-state entry"
                if missing_result
                else None
            ),
            "restart_worker": worker["kind"] == "remote" and (
                return_code == 255 or (return_code == 0 and (not state_fetched or not log_fetched))
            ),
            "return_code": return_code,
            "candidate_failure_count": len(candidate_failures),
            "candidate_failures": candidate_failures,
            "resource_metrics": {
                key: seed_state.get(key)
                for key in (
                    "starting_available_memory_bytes",
                    "minimum_available_memory_bytes",
                    "observed_memory_drop_bytes",
                    "maximum_load_average_1m",
                    "maximum_process_tree_rss_bytes",
                )
            },
            "elapsed_seconds": round(time.monotonic() - started, 2),
            "log": str(result_log_path),
            "dispatch_log": str(log_path),
            "result_json": str(state_path),
            "finished_at": now(),
        }
    except Exception as error:  # Persist worker failures as results so other tasks continue.
        worker_unavailable = worker["kind"] == "remote" and isinstance(
            error, (OSError, subprocess.TimeoutExpired)
        )
        return {
            "task_key": task["key"],
            "task_id": task["id"],
            "suite": task["suite"],
            "seed": task["seed"],
            "worker": worker["name"],
            "status": "worker_unavailable" if worker_unavailable else "needs_triage",
            "failure_class": "worker_unavailable" if worker_unavailable else classify_failure(str(error)),
            "error": str(error),
            "restart_worker": worker_unavailable,
            "return_code": None,
            "candidate_failure_count": 0,
            "candidate_failures": [],
            "resource_metrics": {},
            "elapsed_seconds": round(time.monotonic() - started, 2),
            "log": str(result_log_path),
            "dispatch_log": str(log_path),
            "finished_at": now(),
        }


def write_summaries(state: dict[str, Any], output_dir: Path) -> dict[str, str]:
    groups: dict[str, list[dict[str, Any]]] = {}
    for task in state["tasks"].values():
        if task.get("log") and task.get("manifest"):
            groups.setdefault(task["manifest_sha256"], []).append(task)

    summaries: dict[str, str] = {}
    summarizer = SWEEP_SCRIPT.with_name("summarize_resolver_config_sweep.py")
    for digest, tasks in groups.items():
        manifest = json.loads(Path(tasks[0]["manifest"]).read_text())
        summary_dir = output_dir / "summaries" / f"{tasks[0]['suite']}-{digest[:10]}"
        summary_dir.mkdir(parents=True, exist_ok=True)
        summary_state = {
            "config": {
                "suite": manifest["suite"],
                "schemas": manifest["schemas"],
                "queries_per_schema": manifest.get("queries_per_schema", 5),
                "baseline_variant": manifest.get("baseline_variant", "fixed-baseline"),
                "variants": manifest["variants"],
            },
            "tasks": {
                f"seed-{task['seed']}": {
                    "seed": task["seed"],
                    "log": task["log"],
                    "status": task.get("status"),
                }
                for task in tasks
                if Path(task["log"]).is_file()
            },
        }
        write_json_atomic(summary_dir / "task-state.json", summary_state)
        if summary_state["tasks"]:
            completed = subprocess.run(
                [sys.executable, str(summarizer), str(summary_dir)],
                capture_output=True,
                text=True,
            )
            if completed.returncode == 0:
                summaries[tasks[0]["suite"]] = str(summary_dir)
                print(completed.stdout.rstrip(), flush=True)
            else:
                summaries[tasks[0]["suite"]] = f"summary unavailable: {completed.stderr.strip()}"
    return summaries


def add_task_command(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Append a per-seed task to a running sweep pool.")
    parser.add_argument("queue_file", type=Path)
    parser.add_argument("id")
    parser.add_argument("--manifest", required=True)
    parser.add_argument("--seeds", required=True)
    parser.add_argument("--suite")
    parser.add_argument("--repo-root", type=Path)
    args = parser.parse_args(argv)
    task = {"id": args.id, "manifest": args.manifest, "seeds": args.seeds}
    if args.suite:
        task["suite"] = args.suite
    add_task_to_pool(args.queue_file, args.repo_root.expanduser().resolve() if args.repo_root else repo_root(), task)
    print(f"added task {args.id} to {args.queue_file.expanduser().resolve()}")
    return 0


def add_worker_command(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Register a worker with a running sweep coordinator.")
    parser.add_argument("worker_file", type=Path)
    parser.add_argument("name")
    parser.add_argument("--checkout", required=True)
    args = parser.parse_args(argv)
    add_worker_to_file(args.worker_file, args.name, args.checkout)
    print(f"registered worker {args.name} in {args.worker_file.expanduser().resolve()}")
    return 0


def main(argv: list[str] | None = None) -> int:
    argv = list(sys.argv[1:] if argv is None else argv)
    if argv and argv[0] == "add-task":
        return add_task_command(argv[1:])
    if argv and argv[0] == "add-worker":
        return add_worker_command(argv[1:])
    parser = argparse.ArgumentParser(
        description="Run a resumable per-seed sweep pool on this machine or on remote workers."
    )
    parser.add_argument("queue_file", type=Path, help="Appendable JSON task pool")
    parser.add_argument("--repo-root", type=Path, help="Local checkout; defaults to this script's checkout")
    parser.add_argument("--output-dir", required=True, type=Path, help="Persistent campaign ledger, queue state, and artifacts")
    parser.add_argument(
        "--backend",
        choices=("local", "remote", "autonomous"),
        default="local",
        help="Run tasks in Huey slots on this machine, dispatch them to remote workers from the supervisor, "
        "or publish per-worker queues that worker agents run without a live supervisor",
    )
    parser.add_argument(
        "--transport-module",
        help="Python file whose create_transport() reaches remote workers, or `local` for workers that are checkouts on this machine; "
        "defaults to the checkout's site default, else local",
    )
    parser.add_argument(
        "--remote-worker", dest="remote_worker", action="append", default=[],
        help="Dedicated worker name for the remote and autonomous backends; repeat for a pool",
    )
    parser.add_argument(
        "--remote-worker-root", dest="remote_worker_root", action="append", default=[],
        help="Worker checkout mapping NAME=/absolute/path/to/checkout",
    )
    parser.add_argument("--worker-file", type=Path, help="Append-only JSON registry for workers added while running")
    parser.add_argument("--remote-output-root", default="/tmp/viaduct-sweep-campaigns")
    parser.add_argument(
        "--pause-idle-workers", dest="pause_idle_workers", action="store_true",
        help="Pause configured dedicated workers after the pool drains (needs a transport that supports pausing)",
    )
    parser.add_argument("--workers", type=int, default=1, help="Maximum local worker slots")
    parser.add_argument("--max-worker-slots", type=int, default=16, help="Maximum simultaneous Huey tasks, including dynamically added workers")
    parser.add_argument("--worker-health-interval-seconds", type=float, default=30.0, help="Worker watchdog health check interval")
    parser.add_argument("--watch", action="store_true", help="Keep polling an empty pool so tasks and workers can be added later")
    parser.add_argument("--min-free-gib", type=float, default=1.0)
    parser.add_argument("--initial-task-memory-gib", type=float, default=4.0, help="Initial local memory reservation until measurements exist")
    parser.add_argument("--max-load-per-cpu", type=float, default=2.0)
    parser.add_argument("--resource-poll-seconds", type=int, default=30)
    parser.add_argument("--sample-seconds", type=int, default=15)
    parser.add_argument("--test-timeout-seconds", type=int, default=86400)
    parser.add_argument(
        "--runner-module",
        help="Python file inside the checkout whose create_runner() builds the per-seed command, or `gradle` for the built-in runner; "
        "defaults to the checkout's site default, else Gradle",
    )
    parser.add_argument("--poll-seconds", type=float, default=2.0)
    parser.add_argument("--stale-task-seconds", type=int, default=86520, help="Requeue a Huey dispatch with no result after this lease age")
    parser.add_argument("--retry-needs-triage", action="store_true", help="Explicitly replay tasks marked needs_triage, preserving previous attempts")
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args(argv)

    if args.workers < 1 or args.max_worker_slots < 1 or args.min_free_gib < 0 or args.initial_task_memory_gib <= 0 or args.max_load_per_cpu <= 0:
        raise ValueError("Worker count and resource thresholds must be positive")
    if args.resource_poll_seconds < 1 or args.sample_seconds < 1 or args.poll_seconds <= 0 or args.worker_health_interval_seconds <= 0:
        raise ValueError("Resource and coordinator polling intervals must be positive")
    if args.test_timeout_seconds < 0 or args.stale_task_seconds < 1:
        raise ValueError("Task and lease timeouts must be nonnegative")
    if args.backend in {"remote", "autonomous"} and not (args.remote_worker or args.worker_file):
        raise ValueError(f"--backend {args.backend} requires --remote-worker or --worker-file")
    if args.backend == "local" and (args.remote_worker or args.pause_idle_workers or args.worker_file or args.transport_module):
        raise ValueError("--remote-worker, --worker-file, --transport-module, and --pause-idle-workers require the remote or autonomous backend")
    if args.pause_idle_workers and not (args.remote_worker or args.worker_file):
        raise ValueError("Pausing requires configured dedicated workers")
    if args.watch and args.pause_idle_workers:
        raise ValueError("--watch keeps workers available and cannot be combined with --pause-idle-workers")
    if args.pause_idle_workers and args.backend == "autonomous":
        raise ValueError("--pause-idle-workers is not supported with autonomous worker agents")
    global _TRANSPORT
    _TRANSPORT = load_transport(args.transport_module)
    if args.pause_idle_workers and not _TRANSPORT.supports_pause:
        raise ValueError(f"The {_TRANSPORT.name} transport cannot pause workers")

    pool_file = args.queue_file.expanduser().resolve()
    worker_file = args.worker_file.expanduser().resolve() if args.worker_file else None
    root = args.repo_root.expanduser().resolve() if args.repo_root else repo_root()
    runner_module_spec = resolve_spec(args.runner_module, "runner_module")
    if runner_module_spec and runner_module_spec != "gradle":
        runner_module = Path(runner_module_spec).expanduser().resolve()
        try:
            runner_module_spec = str(runner_module.relative_to(root))
        except ValueError as error:
            raise ValueError(f"The runner module must be inside the checkout so every worker has it: {runner_module}") from error
    if not SWEEP_SCRIPT.is_file():
        raise ValueError(f"Per-seed runner is missing: {SWEEP_SCRIPT}")
    output_dir = args.output_dir.expanduser().resolve()
    state_path = output_dir / "queue-state.json"
    database_path = output_dir / "huey.sqlite3"
    local_roots = parse_worker_roots(args.remote_worker_root)
    missing_roots = set(args.remote_worker) - set(local_roots)
    if args.backend in {"remote", "autonomous"} and missing_roots:
        raise ValueError("Missing --remote-worker-root mappings for: " + ", ".join(sorted(missing_roots)))
    pool = load_pool(pool_file, root)
    configured_workers = load_worker_pool(worker_file) if worker_file else []
    duplicate_workers = set(args.remote_worker) & {worker["name"] for worker in configured_workers}
    if duplicate_workers:
        raise ValueError("Workers are listed both on the command line and worker file: " + ", ".join(sorted(duplicate_workers)))

    if args.dry_run:
        print(f"pool tasks={len(pool)} backend={args.backend}")
        if worker_file:
            print(f"dynamic worker file={worker_file}")
        print(f"campaign state={output_dir}")
        for task in pool.values():
            print(f"{task['id']}: suite={task['suite']} seed={task['seed']} manifest={task['manifest']}")
        return 0

    output_dir.mkdir(parents=True, exist_ok=True)
    coordinator_lock = (output_dir / "coordinator.lock").open("a+")
    try:
        fcntl.flock(coordinator_lock.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError as error:
        raise ValueError(f"Another coordinator owns this campaign directory: {output_dir}") from error
    if state_path.exists():
        state = json.loads(state_path.read_text())
        if state.get("backend") != args.backend or state.get("pool_file") != str(pool_file):
            raise ValueError("Campaign state belongs to a different backend or task pool; use a new output directory")
        if state.get("worker_file", str(worker_file) if worker_file else None) != (str(worker_file) if worker_file else None):
            raise ValueError("Campaign state belongs to a different worker file; use the original path")
        if worker_file:
            state["worker_file"] = str(worker_file)
    else:
        state = {
            "backend": args.backend,
            "pool_file": str(pool_file),
            "worker_file": str(worker_file) if worker_file else None,
            "created_at": now(),
            "tasks": {},
            "last_local_peak_memory_bytes": None,
        }
    for task_key, task in pool.items():
        existing = state["tasks"].get(task_key)
        if existing and existing.get("manifest_sha256") != task["manifest_sha256"]:
            raise ValueError(f"Task identity collision for {task['id']}")
        if existing is None:
            state["tasks"][task_key] = {
                **task,
                "status": "queued",
                "attempts": 0,
                "created_at": now(),
            }
        elif args.retry_needs_triage and existing.get("status") == "needs_triage":
            existing["status"] = "queued"
            existing["retry_requested_at"] = now()
    write_json_atomic(state_path, state)

    if args.backend == "autonomous":
        workers = [
            {"name": name, "kind": "remote", "checkout": local_roots[name]}
            for name in args.remote_worker
        ]
        known_workers = {worker["name"] for worker in workers}
        workers.extend(
            {"name": worker["name"], "kind": "remote", "checkout": worker["checkout"]}
            for worker in configured_workers
            if worker["name"] not in known_workers
        )
        options = {
            "repo_root": str(root),
            "git_revision": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip(),
            "min_free_gib": args.min_free_gib,
            "max_load_per_cpu": args.max_load_per_cpu,
            "resource_poll_seconds": args.resource_poll_seconds,
            "sample_seconds": args.sample_seconds,
            "test_timeout_seconds": args.test_timeout_seconds,
            "runner_module_spec": runner_module_spec,
        }
        campaign_id = hashlib.sha256(str(output_dir).encode()).hexdigest()[:12]
        return run_autonomous_campaign(
            args,
            pool_file,
            output_dir,
            state_path,
            state,
            root,
            workers,
            worker_file,
            options,
            campaign_id,
        )

    from huey import SqliteHuey

    huey = SqliteHuey("resolver-config-sweep", filename=str(database_path), results=True)
    @huey.task(retries=0)
    def run_campaign_task(payload: dict[str, Any]) -> dict[str, Any]:
        return execute_task(payload)

    worker_names = args.remote_worker if args.backend == "remote" else [f"local-{index + 1}" for index in range(args.workers)]
    workers: list[dict[str, Any]] = [
        {"name": name, "kind": args.backend, "checkout": local_roots.get(name)}
        for name in worker_names
    ]
    worker_lock = threading.Lock()
    busy_workers: set[str] = set()
    worker_status: dict[str, dict[str, Any]] = {}
    worker_wake_events: dict[str, threading.Event] = {}
    watchdog_stop = threading.Event()
    watchdog_threads: dict[str, threading.Thread] = {}

    for worker in workers:
        if worker["kind"] == "remote":
            worker_status[worker["name"]] = {
                "healthy": False,
                "checked_at": None,
                "detail": "watchdog starting",
                "consecutive_failures": 0,
            }
            worker_wake_events[worker["name"]] = threading.Event()

    def register_worker(name: str, checkout: str) -> bool:
        existing = next((worker for worker in workers if worker["name"] == name), None)
        if existing:
            if existing.get("checkout") != checkout:
                raise ValueError(f"Worker {name} is already configured with a different checkout")
            return False
        worker = {"name": name, "kind": "remote", "checkout": checkout}
        workers.append(worker)
        with worker_lock:
            worker_status[name] = {"healthy": False, "checked_at": None, "detail": "watchdog starting", "consecutive_failures": 0}
            worker_wake_events[name] = threading.Event()
        return True

    for configured_worker in configured_workers:
        register_worker(configured_worker["name"], configured_worker["checkout"])

    def start_worker_watchdog(worker: dict[str, Any]) -> None:
        if worker["kind"] != "remote" or worker["name"] in watchdog_threads:
            return
        thread = threading.Thread(
            target=worker_watchdog,
            args=(
                worker,
                watchdog_stop,
                worker_wake_events[worker["name"]],
                busy_workers,
                worker_lock,
                worker_status,
                args.worker_health_interval_seconds,
            ),
            name=f"watchdog-{worker['name']}",
            daemon=True,
        )
        watchdog_threads[worker["name"]] = thread
        thread.start()

    consumer_slots = args.workers if args.backend == "local" else args.max_worker_slots
    consumer = huey.create_consumer(workers=consumer_slots, worker_type="thread")
    consumer.start()
    active: dict[str, dict[str, Any]] = {}
    options = {
        "repo_root": str(root),
        "git_revision": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=root, text=True).strip(),
        "min_free_gib": args.min_free_gib,
        "max_load_per_cpu": args.max_load_per_cpu,
        "resource_poll_seconds": args.resource_poll_seconds,
        "sample_seconds": args.sample_seconds,
        "test_timeout_seconds": args.test_timeout_seconds,
        "runner_module_spec": runner_module_spec,
    }
    campaign_id = hashlib.sha256(str(output_dir).encode()).hexdigest()[:12]
    try:
        # Reattach to Huey results recorded before an interrupted coordinator exit.
        for task_key, record in state["tasks"].items():
            if record.get("status") == "interrupted":
                # An interrupted task was stopped by this campaign's shutdown, so any stored Huey
                # result is the SIGTERM outcome rather than a real failure. Rerun it.
                record.pop("huey_id", None)
                record["status"] = "queued"
                continue
            if record.get("status") in {"dispatching", "running"} and record.get("huey_id"):
                if record.get("worker"):
                    busy_workers.add(record["worker"])
                active[task_key] = {
                    "handle": huey.result(record["huey_id"]),
                    "worker": record.get("worker"),
                    "kind": args.backend,
                    "submitted_at": record.get("submitted_at", now()),
                    "recovered": True,
                }

        monitor_workers = args.watch or any(
            record.get("status") in {"queued", "running", "dispatching", "interrupted"}
            for record in state["tasks"].values()
        )
        if monitor_workers:
            for worker in workers:
                start_worker_watchdog(worker)

        while True:
            changed = False
            # The pool is appendable: entries added while the campaign runs enter the same queue.
            latest_pool = load_pool(pool_file, root)
            for task_key, task in latest_pool.items():
                if task_key not in state["tasks"]:
                    state["tasks"][task_key] = {**task, "status": "queued", "attempts": 0, "created_at": now()}
                    changed = True
            if any(
                record.get("status") in {"queued", "running", "dispatching", "interrupted"}
                for record in state["tasks"].values()
            ):
                monitor_workers = True

            if worker_file:
                for configured_worker in load_worker_pool(worker_file):
                    if register_worker(configured_worker["name"], configured_worker["checkout"]):
                        if monitor_workers:
                            start_worker_watchdog(workers[-1])
                        changed = True

            if args.backend == "remote":
                with worker_lock:
                    worker_snapshot = {name: dict(status) for name, status in worker_status.items()}
                if state.get("workers") != worker_snapshot:
                    state["workers"] = worker_snapshot
                    changed = True

            for task_key, running in list(active.items()):
                handle = running["handle"]
                record = state["tasks"][task_key]
                if handle.is_ready():
                    try:
                        result = handle.get(preserve=True)
                    except Exception as error:
                        result = {
                            "task_key": task_key,
                            "task_id": record["id"],
                            "status": "needs_triage",
                            "failure_class": classify_failure(str(error)),
                            "error": str(error),
                            "worker": running.get("worker"),
                            "finished_at": now(),
                        }
                    record.update(result)
                    record["finished_at"] = record.get("finished_at", now())
                    if result.get("failure_class") == "worker_unavailable":
                        worker_name = running.get("worker")
                        retry_count = int(record.get("worker_retries", 0)) + 1
                        retry_delay = min(5 * (2 ** min(retry_count - 1, 4)), 60)
                        record.update({
                            "status": "queued",
                            "last_failure_class": "worker_unavailable",
                            "last_worker_error": result.get("error"),
                            "worker_retries": retry_count,
                            "retry_after_epoch": time.time() + retry_delay,
                        })
                        with worker_lock:
                            status = worker_status.get(worker_name)
                            if status is not None:
                                status["healthy"] = False
                                status["detail"] = result.get("error") or "task transport failed"
                                status["restart_required"] = bool(result.get("restart_worker"))
                    else:
                        record["status"] = result.get("status", "needs_triage")
                    measured_peak = max(
                        int(result.get("resource_metrics", {}).get("maximum_process_tree_rss_bytes") or 0),
                        int(result.get("resource_metrics", {}).get("observed_memory_drop_bytes") or 0),
                    )
                    if measured_peak:
                        if running.get("kind") == "local":
                            state["last_local_peak_memory_bytes"] = max(
                                measured_peak, int(state.get("last_local_peak_memory_bytes") or 0)
                            )
                        else:
                            peaks = state.setdefault("last_worker_peak_memory_bytes", {})
                            peaks[running["worker"]] = max(
                                measured_peak, int(peaks.get(running["worker"]) or 0)
                            )
                    record.pop("huey_id", None)
                    active.pop(task_key)
                    with worker_lock:
                        busy_workers.discard(running.get("worker"))
                        wake_event = worker_wake_events.get(running.get("worker"))
                        if result.get("failure_class") == "worker_unavailable" and wake_event:
                            wake_event.set()
                    changed = True
                    if result.get("failure_class") == "worker_unavailable":
                        print(
                            f"{record['id']}: worker unavailable on {running.get('worker')}; "
                            f"retrying after {retry_delay}s",
                            flush=True,
                        )
                    else:
                        print(f"{record['id']}: {record['status']} worker={record.get('worker')}", flush=True)
                elif running.get("recovered") and time.time() - datetime.fromisoformat(running["submitted_at"]).timestamp() > args.stale_task_seconds:
                    record.update({"status": "queued", "last_failure_class": "stale_dispatch", "worker": None})
                    record["attempts"] = int(record.get("attempts", 0))
                    record.pop("huey_id", None)
                    active.pop(task_key)
                    with worker_lock:
                        busy_workers.discard(running.get("worker"))
                        wake_event = worker_wake_events.get(running.get("worker"))
                        if wake_event:
                            wake_event.set()
                    changed = True
                    print(f"requeue stale Huey dispatch: {record['id']}", flush=True)

            occupied = {entry.get("worker") for entry in active.values()}
            pending = [
                (task_key, record)
                for task_key, record in state["tasks"].items()
                if record.get("status") in {"queued", "interrupted"}
                and task_key not in active
                and float(record.get("retry_after_epoch", 0)) <= time.time()
            ]
            pending.sort(key=lambda item: (item[1].get("created_at", ""), item[1]["id"]))
            for task_key, record in pending:
                if len(active) >= consumer_slots:
                    break
                with worker_lock:
                    worker = next(
                        (
                            candidate
                            for candidate in workers
                            if candidate["name"] not in occupied
                            and (
                                candidate["kind"] == "local"
                                or worker_status.get(candidate["name"], {}).get("healthy", False)
                            )
                        ),
                        None,
                    )
                    if worker and worker["kind"] == "remote":
                        busy_workers.add(worker["name"])
                if worker is None:
                    break
                if worker["kind"] == "local":
                    available = local_memory_bytes()
                    cpu_count = os.cpu_count() or 1
                    current_load = load_average()
                    previous_peak = state.get("last_local_peak_memory_bytes")
                    reservation = int(previous_peak) if previous_peak else int(args.initial_task_memory_gib * 2**30)
                    local_active = sum(1 for entry in active.values() if entry.get("kind") == "local")
                    required = int(args.min_free_gib * 2**30) + reservation * (local_active + 1)
                    if available < required or current_load >= args.max_load_per_cpu * cpu_count:
                        continue
                attempt = int(record.get("attempts", 0)) + 1
                task_output = output_dir / "tasks" / task_key / f"attempt-{attempt}"
                log_path = output_dir / "logs" / f"{task_key}-attempt-{attempt}.log"
                worker_output = f"{args.remote_output_root.rstrip('/')}/{campaign_id}/{task_key}/attempt-{attempt}"
                local_artifact_dir = output_dir / "tasks" / task_key / f"attempt-{attempt}"
                payload = {
                    "task": {key: record[key] for key in ("id", "key", "group_id", "manifest", "manifest_relpath", "suite", "seed")},
                    "worker": worker,
                    "options": {
                        **options,
                        "min_free_gib": (
                            args.min_free_gib
                            + int(state.get("last_worker_peak_memory_bytes", {}).get(worker["name"]) or 0) / 2**30
                            if worker["kind"] == "remote"
                            else args.min_free_gib
                        ),
                    },
                    "output_dir": str(task_output) if worker["kind"] == "local" else worker_output,
                    "local_artifact_dir": str(local_artifact_dir),
                    "log_path": str(log_path),
                }
                if args.dry_run:
                    continue
                submitted = now()
                huey_id = f"r{task_key}-a{attempt}"
                record.update({
                    "status": "dispatching",
                    "attempts": attempt,
                    "worker": worker["name"],
                    "huey_id": huey_id,
                    "submitted_at": submitted,
                    "started_at": submitted,
                    "log": str(log_path),
                    "attempt_output_dir": str(local_artifact_dir),
                })
                write_json_atomic(state_path, state)
                handle = huey.enqueue(run_campaign_task.s(payload, id=huey_id))
                record["status"] = "running"
                active[task_key] = {
                    "handle": handle,
                    "worker": worker["name"],
                    "kind": worker["kind"],
                    "submitted_at": submitted,
                    "recovered": False,
                }
                occupied.add(worker["name"])
                changed = True
                print(f"start {record['id']} on {worker['name']} attempt={attempt}", flush=True)
            if changed:
                write_json_atomic(state_path, state)

            unfinished = any(record.get("status") in {"queued", "running", "interrupted"} for record in state["tasks"].values())
            if unfinished and state.get("status") != "running":
                state["status"] = "running"
                state.pop("finished_at", None)
                changed = True
            if not unfinished and not active:
                # Re-read once after draining to pick up a pool append near campaign completion.
                final_pool = load_pool(pool_file, root)
                unseen = set(final_pool) - set(state["tasks"])
                if unseen:
                    for key in unseen:
                        task = final_pool[key]
                        state["tasks"][key] = {**task, "status": "queued", "attempts": 0, "created_at": now()}
                    write_json_atomic(state_path, state)
                    continue
                if args.watch:
                    if state.get("status") != "waiting_for_tasks":
                        state["status"] = "waiting_for_tasks"
                        changed = True
                    state.pop("finished_at", None)
                    if changed:
                        write_json_atomic(state_path, state)
                    time.sleep(args.poll_seconds)
                    continue
                break
            if changed:
                write_json_atomic(state_path, state)
            time.sleep(args.poll_seconds)
    except KeyboardInterrupt:
        with _ACTIVE_LOCK:
            processes = list(_ACTIVE_PROCESSES.values())
        for process in processes:
            terminate_process(process)
        for record in state["tasks"].values():
            if record.get("status") == "running":
                record["status"] = "interrupted"
                record["interrupted_at"] = now()
        write_json_atomic(state_path, state)
        print(f"campaign interrupted; resume with the same output directory: {output_dir}", flush=True)
        return 130
    finally:
        watchdog_stop.set()
        for wake_event in worker_wake_events.values():
            wake_event.set()
        for thread in watchdog_threads.values():
            thread.join(timeout=2)
        consumer.stop(graceful=True)

    state["finished_at"] = now()
    triage = [record["id"] for record in state["tasks"].values() if record.get("status") == "needs_triage"]
    state["status"] = "complete_with_triage" if triage else "complete"
    state["needs_triage"] = triage
    state["summaries"] = write_summaries(state, output_dir)
    write_json_atomic(state_path, state)
    if args.backend == "remote" and args.pause_idle_workers:
        pause_failures = []
        for worker in workers:
            if worker["kind"] != "remote":
                continue
            name = worker["name"]
            paused, detail = _TRANSPORT.pause(worker, 900)
            if not paused:
                pause_failures.append(name)
                print(f"failed to pause worker {name}: {detail}", file=sys.stderr)
        state["paused_workers"] = [worker["name"] for worker in workers if worker["kind"] == "remote" and worker["name"] not in pause_failures]
        state["pause_failures"] = pause_failures
        write_json_atomic(state_path, state)
    print(f"campaign {state['status']}; state={state_path}; triage={len(triage)}", flush=True)
    return 0 if not triage else 2


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (OSError, RuntimeError, ValueError, subprocess.CalledProcessError, json.JSONDecodeError) as error:
        print(f"Error: {error}", file=sys.stderr)
        raise SystemExit(1) from error
