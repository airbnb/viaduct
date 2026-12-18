#!/usr/bin/env python3
"""Watch a sweep queue, diagnose failed seeds, and enqueue safe follow-ups."""

from __future__ import annotations

import argparse
import base64
import fcntl
import hashlib
import json
import re
import shlex
import subprocess
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from worker_transport import LocalTransport, WorkerTransport, load_transport

_TRANSPORT: WorkerTransport = LocalTransport()
FANOUT_STACK_MARKERS = (
    "stackoverflowerror",
    "resolver invocation limit",
    "recursive resolver",
    "fanout",
    "fan-out",
)
PASSIVE_FANOUT_STACK_MARKERS = (
    "objectcellstore.reserve",
    "sharedpassivevalueresolutionlogic.resolvepassivevalues",
)
RESOLVER_TIMEOUT_MARKERS = (
    "timeoutcancellationexception",
    "timed out waiting",
)
COVERAGE_EXPANSION_MARKERS = (
    "coveragepathencoder",
    "resolvercoverageextractor",
    "testcasegenerator",
)
RESOURCE_MARKERS = (
    "cgroup out of memory",
    "oom_kill",
    "oom-kill",
    "killed process",
    "exit code 137",
    "exit status 137",
)


def now() -> str:
    return datetime.now(timezone.utc).isoformat()


def read_json(path: Path, fallback: Any) -> Any:
    try:
        return json.loads(path.read_text())
    except FileNotFoundError:
        return fallback


def write_json_atomic(path: Path, value: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(value, indent=2, sort_keys=True) + "\n")
    temporary.replace(path)


def text_file(path_value: str | None) -> str:
    if not path_value:
        return ""
    path = Path(path_value)
    try:
        return path.read_text(errors="replace")
    except OSError:
        return ""


def task_evidence(task: dict[str, Any]) -> dict[str, Any]:
    attempt_dir = Path(task.get("attempt_output_dir", ""))
    state_path = Path(task.get("result_json", "")) if task.get("result_json") else attempt_dir / "remote-task-state.json"
    seed_log = attempt_dir / "remote-seed.log"
    if task.get("log") and Path(task["log"]).name == "remote-seed.log":
        seed_log = Path(task["log"])
    dispatch_log = Path(task["dispatch_log"]) if task.get("dispatch_log") else None

    result = read_json(state_path, {})
    seed_key = f"seed-{task.get('seed')}"
    seed_state = result.get("tasks", {}).get(seed_key, {})
    log_parts = [text_file(str(seed_log))]
    if dispatch_log:
        log_parts.append(text_file(str(dispatch_log)))
    output = "\n".join(log_parts)
    starts = re.findall(r"START\s+seed=\d+\s+variant=([^\s]+)", output)
    failed_variants = re.findall(
        r"CANDIDATE_FAILED\s+seed=\d+\s+variant=([^\s]+)", output
    )
    case_match = re.search(r"Test case:\s*([^\s]+)", output)
    causes = re.findall(r"(?:Caused by:\s*|<-\s*)([^\n]+)", output)
    cause = causes[0].strip() if causes else ""
    lowered = output.lower()

    if any(marker in lowered for marker in FANOUT_STACK_MARKERS):
        category = "fanout_suspected"
        confidence = "high"
        rationale = "Failure log contains an explicit recursion/fanout signature."
    elif all(marker in lowered for marker in PASSIVE_FANOUT_STACK_MARKERS) and any(
        marker in lowered for marker in RESOLVER_TIMEOUT_MARKERS
    ):
        category = "fanout_suspected"
        confidence = "medium"
        rationale = (
            "A resolver timeout coincided with passive-value materialization repeatedly "
            "reserving result cells; this matches the observed fanout signature."
        )
    elif "outofmemoryerror" in lowered and any(marker in lowered for marker in COVERAGE_EXPANSION_MARKERS):
        category = "fanout_suspected"
        confidence = "medium"
        rationale = "JVM OOM occurred while serializing/extracting generated coverage paths; this points to case expansion, but a coverage-code defect remains possible."
    elif any(marker in lowered for marker in RESOURCE_MARKERS) or task.get("return_code") in (137, 143, -9, -15):
        category = "resource_failure_suspected"
        confidence = "medium"
        rationale = "Failure contains an OS/container resource termination signature."
    elif "assertionerror" in lowered or "tests failed" in lowered or "test failed" in lowered:
        category = "bug_suspected"
        confidence = "low"
        rationale = "A test assertion failed without a clear fanout or infrastructure signature."
    else:
        category = "unknown"
        confidence = "low"
        rationale = "Available artifacts do not identify a cause."

    return {
        "category": category,
        "confidence": confidence,
        "rationale": rationale,
        "failing_variant": (
            failed_variants[-1] if failed_variants else (starts[-1] if starts else None)
        ),
        "test_case": case_match.group(1) if case_match else None,
        "cause": cause,
        "result_json": str(state_path),
        "seed_log": str(seed_log),
        "dispatch_log": str(dispatch_log) if dispatch_log else None,
        "output_excerpt": next(
            (line.strip() for line in output.splitlines() if "OutOfMemoryError" in line or "StackOverflowError" in line or "CANDIDATE_FAILED" in line),
            "",
        ),
    }


def make_manifest(source_path: Path, output_path: Path, *, variants: list[dict[str, Any]], baseline: str, metadata: dict[str, Any]) -> None:
    manifest = json.loads(source_path.read_text())
    manifest["variants"] = variants
    manifest["baseline_variant"] = baseline
    manifest["triage"] = metadata
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(json.dumps(manifest, indent=2) + "\n")


def sync_manifest(remote_workers: dict[str, str], repo_root: Path, manifest_path: Path) -> None:
    relative_path = manifest_path.relative_to(repo_root).as_posix()
    encoded = base64.b64encode(manifest_path.read_bytes()).decode("ascii")
    for name, checkout in remote_workers.items():
        remote_path = Path(checkout) / relative_path
        remote_python = (
            "import base64,pathlib; p=pathlib.Path("
            + repr(str(remote_path))
            + "); p.parent.mkdir(parents=True, exist_ok=True); p.write_bytes(base64.b64decode("
            + repr(encoded)
            + "))"
        )
        completed = _TRANSPORT.run(
            {"name": name, "checkout": checkout}, shlex.join(["python3", "-c", remote_python]), 120
        )
        if completed.returncode != 0:
            raise subprocess.CalledProcessError(
                completed.returncode, "sync manifest", completed.stdout, completed.stderr
            )


def enqueue_followup(
    pool_path: Path,
    lock_path: Path,
    group_id: str,
    manifest_relpath: str,
    suite: str,
    seed: int,
    reason: str,
) -> bool:
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    with lock_path.open("a+") as lock:
        fcntl.flock(lock.fileno(), fcntl.LOCK_EX)
        pool = json.loads(pool_path.read_text())
        tasks = pool.setdefault("tasks", [])
        if any(task.get("id") == group_id for task in tasks):
            return False
        tasks.append(
            {
                "id": group_id,
                "manifest": manifest_relpath,
                "suite": suite,
                "seeds": str(seed),
                "reason": reason,
            }
        )
        temporary = pool_path.with_suffix(pool_path.suffix + ".tmp")
        temporary.write_text(json.dumps(pool, indent=2) + "\n")
        temporary.replace(pool_path)
        return True


def group_id(prefix: str, task_key: str, variant: str | None = None) -> str:
    suffix = re.sub(r"[^A-Za-z0-9_.-]+", "-", variant or "all")
    return f"auto-triage-{prefix}-{task_key[:10]}-{suffix}"[:120]


def create_followups(
    task: dict[str, Any],
    evidence: dict[str, Any],
    repo_root: Path,
    pool_path: Path,
    pool_lock_path: Path,
    remote_workers: dict[str, str],
) -> list[dict[str, str]]:
    manifest_path = Path(task["manifest"])
    manifest = json.loads(manifest_path.read_text())
    variants = manifest.get("variants", [])
    failing_name = evidence.get("failing_variant")
    failing_variant = next((variant for variant in variants if variant.get("name") == failing_name), None)
    digest = hashlib.sha256(task["key"].encode()).hexdigest()[:10]
    followups: list[dict[str, str]] = []
    triage_dir = manifest_path.parent / "triage-manifests"

    def add_task(prefix: str, variant_set: list[dict[str, Any]], baseline: str, reason: str) -> None:
        name = f"{prefix}-{digest}-{task['seed']}.json"
        generated = triage_dir / name
        metadata = {"source_task": task["id"], "reason": reason, "generated_at": now()}
        make_manifest(manifest_path, generated, variants=variant_set, baseline=baseline, metadata=metadata)
        sync_manifest(remote_workers, repo_root, generated)
        relative = generated.relative_to(pool_path.parent).as_posix()
        identifier = group_id(prefix, task["key"], failing_name)
        added = enqueue_followup(
            pool_path, pool_lock_path, identifier, relative, task["suite"], int(task["seed"]), reason
        )
        followups.append({"id": f"{identifier}-seed-{task['seed']}", "manifest": str(generated), "queued": str(added).lower()})

    category = evidence["category"]
    if category in {"fanout_suspected", "bug_suspected"} and failing_variant:
        add_task(
            "triage-focus",
            [failing_variant],
            failing_variant["name"],
            f"Focused replay of {task['id']} variant {failing_variant['name']} to distinguish a repeatable fanout/coverage failure from a code regression.",
        )
        if (
            category == "fanout_suspected"
            and task.get("status") != "complete_with_candidate_failures"
        ):
            remaining = [variant for variant in variants if variant.get("name") != failing_variant["name"]]
            baseline = manifest.get("baseline_variant", "")
            if remaining and any(variant.get("name") == baseline for variant in remaining):
                add_task(
                    "triage-without-failing-variant",
                    remaining,
                    baseline,
                    f"Continue seed {task['seed']} comparisons excluding suspected fanout variant {failing_variant['name']}; preserve original failure for follow-up.",
                )
    elif category == "resource_failure_suspected":
        add_task(
            "triage-resource-retry",
            variants,
            manifest.get("baseline_variant", variants[0]["name"] if variants else ""),
            f"Retry {task['id']} after an OS/container resource failure; preserve the original attempt.",
        )
    return followups


def analyze_followups(report: dict[str, Any], queue_state: dict[str, Any]) -> bool:
    changed = False
    records_by_id = {task.get("id"): task for task in queue_state.get("tasks", {}).values()}
    for source in report.get("triaged", {}).values():
        for followup in source.get("followups", []):
            if followup.get("status"):
                continue
            task = records_by_id.get(followup["id"])
            if task and task.get("status") in {"complete", "complete_with_candidate_failures", "needs_triage"}:
                followup["status"] = task["status"]
                followup["finished_at"] = task.get("finished_at")
                if task["status"] == "needs_triage":
                    evidence = task_evidence(task)
                    source_category = source["evidence"]["category"]
                    if source_category == "fanout_suspected" and evidence["category"] == "fanout_suspected":
                        followup["conclusion"] = "fanout_or_coverage_expansion_reproduced; original case retained"
                    elif source_category == "bug_suspected" and evidence["category"] == "bug_suspected":
                        followup["conclusion"] = "same failure reproduced in focused replay; bug candidate preserved with exact case"
                    else:
                        followup["conclusion"] = f"follow-up triage: {evidence['category']}"
                else:
                    followup["conclusion"] = "follow-up completed; inspect its per-seed summary for measured candidates"
                changed = True
    return changed


def triage_once(
    queue_state_path: Path,
    report_path: Path,
    pool_path: Path,
    repo_root: Path,
    remote_workers: dict[str, str],
) -> list[str]:
    queue_state = read_json(queue_state_path, {})
    report = read_json(report_path, {"triaged": {}})
    events: list[str] = []
    changed = analyze_followups(report, queue_state)
    pool_lock_path = report_path.with_name("queue-pool.triage.lock")

    for task_key, task in queue_state.get("tasks", {}).items():
        if task.get("status") not in {"needs_triage", "complete_with_candidate_failures"}:
            continue
        existing = report["triaged"].get(task_key)
        if existing:
            if existing.get("action_error") and not existing.get("followups"):
                try:
                    existing["followups"] = create_followups(
                        task, existing["evidence"], repo_root, pool_path, pool_lock_path, remote_workers
                    )
                    existing.pop("action_error", None)
                    if existing["evidence"]["category"] == "fanout_suspected":
                        existing["resolution"] = "suspected fanout isolated; remaining variants queued; focused replay queued"
                    elif existing["evidence"]["category"] == "bug_suspected":
                        existing["resolution"] = "focused replay queued; if the same failure repeats, preserve as a bug candidate"
                    elif existing["evidence"]["category"] == "resource_failure_suspected":
                        existing["resolution"] = "resource retry queued on the configured worker pool"
                    events.append(f"retried triage action for {task.get('id')}: {existing['resolution']}")
                except Exception as error:
                    existing["action_error"] = str(error)
                    events.append(f"triage action still failing for {task.get('id')}: {error}")
                changed = True
            continue
        evidence = task_evidence(task)
        record = {
            "task_id": task.get("id"),
            "task_key": task_key,
            "first_seen_at": now(),
            "evidence": evidence,
            "followups": [],
            "resolution": "pending",
        }
        if task.get("id", "").startswith("auto-triage-"):
            record["resolution"] = "follow-up failed; preserved for manual review to prevent recursive auto-triage"
        else:
            try:
                record["followups"] = create_followups(
                    task, evidence, repo_root, pool_path, pool_lock_path, remote_workers
                )
                if evidence["category"] == "fanout_suspected":
                    record["resolution"] = "suspected fanout isolated; remaining variants queued; focused replay queued"
                elif evidence["category"] == "bug_suspected":
                    record["resolution"] = "focused replay queued; if the same failure repeats, preserve as a bug candidate"
                elif evidence["category"] == "resource_failure_suspected":
                    record["resolution"] = "resource retry queued on the configured worker pool"
                else:
                    record["resolution"] = "insufficient evidence; preserve in triage without dropping the case"
            except Exception as error:
                record["action_error"] = str(error)
                record["resolution"] = "triage action failed; original evidence remains preserved"
        report["triaged"][task_key] = record
        events.append(f"triaged {task.get('id')}: {record['resolution']}")
        changed = True

    if changed:
        report["updated_at"] = now()
        write_json_atomic(report_path, report)
    return events


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--queue-state", type=Path, required=True)
    parser.add_argument("--queue-file", type=Path, required=True)
    parser.add_argument("--repo-root", type=Path, required=True)
    parser.add_argument("--report", type=Path)
    parser.add_argument(
        "--remote-worker-root", dest="remote_worker_root", action="append", default=[],
        help="Mapping NAME=/absolute/path/to/checkout",
    )
    parser.add_argument(
        "--transport-module",
        help="Python file whose create_transport() reaches the workers, or `local`; defaults to the checkout's site default, else local",
    )
    parser.add_argument("--poll-seconds", type=float, default=15)
    parser.add_argument("--once", action="store_true")
    args = parser.parse_args()
    global _TRANSPORT
    _TRANSPORT = load_transport(args.transport_module)
    remote_workers: dict[str, str] = {}
    for value in args.remote_worker_root:
        name, separator, path = value.partition("=")
        if not separator or not name or not Path(path).is_absolute():
            raise ValueError("Worker roots must be NAME=/absolute/path/to/checkout")
        remote_workers[name] = path
    if not remote_workers:
        raise ValueError("At least one --remote-worker-root is required")

    repo_root = args.repo_root.expanduser().resolve()
    queue_state = args.queue_state.expanduser().resolve()
    pool_path = args.queue_file.expanduser().resolve()
    report_path = args.report.expanduser().resolve() if args.report else queue_state.parent / "triage-report.json"
    while True:
        for event in triage_once(queue_state, report_path, pool_path, repo_root, remote_workers):
            print(event, flush=True)
        if args.once:
            return 0
        time.sleep(max(args.poll_seconds, 1))


if __name__ == "__main__":
    raise SystemExit(main())
