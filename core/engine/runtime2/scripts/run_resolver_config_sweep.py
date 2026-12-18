#!/usr/bin/env python3
"""Run a resumable, resource-gated resolver-config sweep one seed at a time."""

import argparse
import json
import os
import re
import signal
import shutil
import subprocess
import sys
import time
from datetime import datetime, timezone
from pathlib import Path
from typing import Optional

from seed_runner import SeedRunner, load_seed_runner


ID_PATTERN = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]*")


def parse_seeds(spec: str) -> list[int]:
    seeds = []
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
    if not seeds:
        raise ValueError("At least one seed is required")
    if len(seeds) != len(set(seeds)):
        raise ValueError("Seed list contains duplicates")
    return seeds


def read_manifest(path: Path) -> dict[str, object]:
    manifest = json.loads(path.read_text())
    suite = manifest.get("suite")
    schemas = manifest.get("schemas")
    queries_per_schema = manifest.get("queries_per_schema", 5)
    variants = manifest.get("variants")
    baseline = manifest.get("baseline_variant", "fixed-baseline")
    if not isinstance(suite, str) or not suite.strip():
        raise ValueError("Manifest must define a nonempty suite ID")
    if not isinstance(schemas, int) or schemas < 1:
        raise ValueError("Manifest schemas must be a positive integer")
    if not isinstance(queries_per_schema, int) or queries_per_schema < 1:
        raise ValueError("Manifest queries_per_schema must be a positive integer")
    if not isinstance(variants, list) or not variants:
        raise ValueError("Manifest must contain at least one variant")

    normalized = []
    names = set()
    for variant in variants:
        if not isinstance(variant, dict):
            raise ValueError("Each variant must be a JSON object")
        name = variant.get("name")
        overrides = variant.get("overrides", "")
        if not isinstance(name, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]*", name):
            raise ValueError(f"Invalid variant name: {name!r}")
        if name in names:
            raise ValueError(f"Duplicate variant name: {name}")
        if not isinstance(overrides, str) or "|" in overrides or "\n" in overrides:
            raise ValueError(f"Invalid overrides for variant {name}")
        names.add(name)
        normalized.append({"name": name, "overrides": overrides})
    if baseline not in names:
        raise ValueError(f"Baseline variant {baseline!r} is absent from the manifest")

    return {
        "suite": suite,
        "schemas": schemas,
        "queries_per_schema": queries_per_schema,
        "baseline_variant": baseline,
        "variants": normalized,
    }


def repo_root(script_dir: Path) -> Path:
    return Path(
        subprocess.check_output(
            ["git", "rev-parse", "--show-toplevel"], cwd=script_dir, text=True
        ).strip()
    )


def vm_available_bytes() -> int:
    if shutil.which("vm_stat"):
        output = subprocess.run(["vm_stat"], check=True, capture_output=True, text=True).stdout
        match = re.search(r"page size of (\d+) bytes", output)
        page_size = int(match.group(1)) if match else 16384
        labels = ("Pages free", "Pages inactive", "Pages speculative", "Pages purgeable")
        available_pages = 0
        for label in labels:
            found = re.search(rf"^{re.escape(label)}:\s+(\d+)", output, re.MULTILINE)
            if found:
                available_pages += int(found.group(1))
        return available_pages * page_size

    meminfo = Path("/proc/meminfo")
    if meminfo.is_file():
        output = meminfo.read_text()
        match = re.search(r"^MemAvailable:\s+(\d+)\s+kB$", output, re.MULTILINE)
        if match:
            return int(match.group(1)) * 1024

    return os.sysconf("SC_AVPHYS_PAGES") * os.sysconf("SC_PAGE_SIZE")

def load_average() -> float:
    try:
        return os.getloadavg()[0]
    except (AttributeError, OSError):
        return 0.0


def process_tree_rss_bytes(root_pid: int) -> int:
    output = subprocess.run(
        ["ps", "-axo", "pid=,ppid=,rss="], capture_output=True, text=True
    ).stdout
    children: dict[int, list[int]] = {}
    rss_by_pid: dict[int, int] = {}
    for line in output.splitlines():
        parts = line.split()
        if len(parts) != 3:
            continue
        try:
            pid, parent_pid, rss_kib = map(int, parts)
        except ValueError:
            continue
        children.setdefault(parent_pid, []).append(pid)
        rss_by_pid[pid] = rss_kib

    pending = [root_pid]
    total_kib = 0
    while pending:
        pid = pending.pop()
        total_kib += rss_by_pid.get(pid, 0)
        pending.extend(children.get(pid, []))
    return total_kib * 1024


def write_json_atomic(path: Path, data: dict[str, object]) -> None:
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(data, indent=2, sort_keys=True) + "\n")
    temporary.replace(path)


def wait_for_capacity(
    minimum_memory_bytes: int, maximum_load_per_cpu: float, poll_seconds: int
) -> dict[str, object]:
    cpu_count = os.cpu_count() or 1
    while True:
        available = vm_available_bytes()
        load = load_average()
        if available >= minimum_memory_bytes and load < maximum_load_per_cpu * cpu_count:
            return {"available_memory_bytes": available, "load_average_1m": load}
        print(
            f"capacity gate: available_memory={available / 2**30:.2f} GiB "
            f"(minimum {minimum_memory_bytes / 2**30:.2f} GiB), "
            f"load_1m={load:.2f}/{cpu_count} CPUs "
            f"(limit {maximum_load_per_cpu:.2f}x); retrying in {poll_seconds}s",
            flush=True,
        )
        time.sleep(poll_seconds)


def required_memory_bytes(
    minimum_memory_bytes: int, last_observed_consumption: Optional[int]
) -> int:
    if last_observed_consumption is None:
        return minimum_memory_bytes
    return max(minimum_memory_bytes, last_observed_consumption)


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Run one Runtime2 generator-config sweep task per seed."
    )
    parser.add_argument("manifest", type=Path, help="JSON file describing the suite and variants")
    parser.add_argument("--repo-root", type=Path, help="Checkout to run the sweep in (defaults to this script's checkout)")
    parser.add_argument("--runner-module", help="Python file whose create_runner() builds the per-seed command, or `gradle` for the built-in runner; defaults to the checkout's site default, else Gradle")
    parser.add_argument("--seeds", required=True, help="Seeds, e.g. 7-36 or 7-12,20,22-24")
    parser.add_argument("--suite-id", help="Override the suite ID from the manifest for a shared task-pool template")
    parser.add_argument("--output-dir", required=True, type=Path, help="Persistent logs and task-state directory")
    parser.add_argument("--min-free-gib", type=float, default=1.0, help="Minimum free memory before starting a seed")
    parser.add_argument("--max-load-per-cpu", type=float, default=2.0, help="Start only below this load-average multiple")
    parser.add_argument("--resource-poll-seconds", type=int, default=30, help="Delay before rechecking a blocked capacity gate")
    parser.add_argument("--sample-seconds", type=int, default=15, help="Resource sampling interval while the seed runs")
    parser.add_argument(
        "--test-timeout-seconds",
        type=int,
        default=86400,
        help="Upper-bound time per seed; use 0 for no limit",
    )
    parser.add_argument("--dry-run", action="store_true", help="Print tasks without creating state or running the sweep")
    args = parser.parse_args()
    if args.min_free_gib < 0 or args.max_load_per_cpu <= 0:
        raise ValueError("Resource thresholds must be positive")
    if args.resource_poll_seconds < 1 or args.sample_seconds < 1:
        raise ValueError("Resource intervals must be positive")
    if args.test_timeout_seconds < 0:
        raise ValueError("Test timeout cannot be negative")

    seeds = parse_seeds(args.seeds)
    manifest = read_manifest(args.manifest)
    if args.suite_id:
        if not ID_PATTERN.fullmatch(args.suite_id):
            raise ValueError(f"Invalid suite id: {args.suite_id}")
        manifest["suite"] = args.suite_id
    root = args.repo_root.expanduser().resolve() if args.repo_root else repo_root(Path(__file__).resolve().parent)
    workdir = root / Path(__file__).resolve().parent.relative_to(repo_root(Path(__file__).resolve().parent))
    runner = load_seed_runner(args.runner_module)
    runner.validate_checkout(root, workdir)
    run_dir = args.output_dir.expanduser().resolve()
    state_path = run_dir / "task-state.json"
    for seed in seeds:
        if args.dry_run:
            print(" ".join(runner.command(root, workdir, manifest, seed, args.test_timeout_seconds).argv))
    if args.dry_run:
        return 0

    run_dir.mkdir(parents=True, exist_ok=True)
    state_config = dict(manifest)
    if state_path.exists():
        state = json.loads(state_path.read_text())
        if state.get("config") != state_config:
            raise ValueError("Existing task state belongs to a different manifest; use a new output directory")
    else:
        state = {"config": state_config, "tasks": {}}

    last_observed_consumption = state.get("last_observed_consumption_bytes")
    if last_observed_consumption is not None:
        last_observed_consumption = int(last_observed_consumption)
    for seed in seeds:
        task_id = f"seed-{seed}"
        task = state["tasks"].setdefault(task_id, {"seed": seed, "status": "queued", "attempts": 0})
        if task.get("status") in {"complete", "complete_with_candidate_failures"}:
            print(f"skip {task_id}: already complete", flush=True)
            continue

        required_memory = required_memory_bytes(
            int(args.min_free_gib * 2**30), last_observed_consumption
        )
        before = wait_for_capacity(required_memory, args.max_load_per_cpu, args.resource_poll_seconds)
        log_path = run_dir / f"{task_id}.log"
        task.update(
            {
                "status": "running",
                "attempts": int(task.get("attempts", 0)) + 1,
                "started_at": datetime.now(timezone.utc).isoformat(),
                "schemas": manifest["schemas"],
                "variant_count": len(manifest["variants"]),
                "log": str(log_path),
            }
        )
        write_json_atomic(state_path, state)

        started = time.monotonic()
        minimum_available = int(before["available_memory_bytes"])
        maximum_load = float(before["load_average_1m"])
        maximum_process_tree_rss = 0
        seed_command = runner.command(root, workdir, manifest, seed, args.test_timeout_seconds)
        print(f"start {task_id}: {len(manifest['variants'])} variants; log={log_path}", flush=True)
        with log_path.open("w") as log:
            process = subprocess.Popen(
                seed_command.argv,
                cwd=seed_command.cwd,
                env=seed_command.env or None,
                stdout=log,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
            # The seed command runs in its own session, so a SIGTERM from the worker or coordinator would
            # otherwise leave it running; translate it into the KeyboardInterrupt cleanup path.
            def raise_interrupt(signum: int, frame: object) -> None:
                raise KeyboardInterrupt

            previous_sigterm = signal.signal(signal.SIGTERM, raise_interrupt)
            try:
                timed_out = False
                while process.poll() is None:
                    if (
                        args.test_timeout_seconds > 0
                        and not runner.enforces_timeout
                        and time.monotonic() - started > args.test_timeout_seconds
                    ):
                        timed_out = True
                        os.killpg(process.pid, signal.SIGTERM)
                        try:
                            process.wait(timeout=30)
                        except subprocess.TimeoutExpired:
                            os.killpg(process.pid, signal.SIGKILL)
                            process.wait()
                        break
                    maximum_process_tree_rss = max(
                        maximum_process_tree_rss, process_tree_rss_bytes(process.pid)
                    )
                    time.sleep(args.sample_seconds)
                    current_available = vm_available_bytes()
                    current_load = load_average()
                    minimum_available = min(minimum_available, current_available)
                    maximum_load = max(maximum_load, current_load)
                return_code = process.returncode
                if timed_out:
                    log.write(f"\nSeed exceeded the {args.test_timeout_seconds}s time limit and was stopped\n")
            except KeyboardInterrupt:
                os.killpg(process.pid, signal.SIGTERM)
                try:
                    process.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    os.killpg(process.pid, signal.SIGKILL)
                    process.wait()
                task.update(
                    {
                        "status": "interrupted",
                        "finished_at": datetime.now(timezone.utc).isoformat(),
                        "elapsed_seconds": round(time.monotonic() - started, 2),
                    }
                )
                write_json_atomic(state_path, state)
                return 130
            finally:
                signal.signal(signal.SIGTERM, previous_sigterm)

        elapsed = time.monotonic() - started
        last_observed_consumption = max(0, int(before["available_memory_bytes"]) - minimum_available)
        state["last_observed_consumption_bytes"] = last_observed_consumption
        failure_lines = [
            line.strip()
            for line in log_path.read_text(errors="replace").splitlines()
            if "CANDIDATE_FAILED" in line
        ]
        task.update(
            {
                "status": (
                    "complete_with_candidate_failures" if failure_lines else "complete"
                ) if return_code == 0 else "failed",
                "finished_at": datetime.now(timezone.utc).isoformat(),
                "return_code": return_code,
                "elapsed_seconds": round(elapsed, 2),
                "starting_available_memory_bytes": before["available_memory_bytes"],
                "minimum_available_memory_bytes": minimum_available,
                "observed_memory_drop_bytes": last_observed_consumption,
                "maximum_load_average_1m": round(maximum_load, 2),
                "maximum_process_tree_rss_bytes": maximum_process_tree_rss,
                "candidate_failure_count": len(failure_lines),
                "candidate_failures": failure_lines,
            }
        )
        write_json_atomic(state_path, state)
        print(
            f"{task_id}: {task['status']} elapsed={elapsed:.1f}s "
            f"min_available={minimum_available / 2**30:.2f}GiB "
            f"peak_load={maximum_load:.2f}/{os.cpu_count()} "
            f"peak_process_tree_rss={maximum_process_tree_rss / 2**30:.2f}GiB",
            flush=True,
        )
        if return_code != 0:
            print("stopping at the first failed seed; state and logs are preserved", flush=True)
            return return_code

    print(f"queue complete; state={state_path}", flush=True)
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (OSError, RuntimeError, ValueError, subprocess.CalledProcessError, json.JSONDecodeError) as error:
        print(f"Error: {error}", file=sys.stderr)
        raise SystemExit(1) from error
