#!/usr/bin/env python3
"""Summarize per-seed resolver-config sweep logs and paired D0 differences."""

import argparse
import csv
import itertools
import json
import math
import re
import sys
from pathlib import Path


T_CRIT_95 = {
    1: 12.706, 2: 4.303, 3: 3.182, 4: 2.776, 5: 2.571, 6: 2.447, 7: 2.365,
    8: 2.306, 9: 2.262, 10: 2.228, 11: 2.201, 12: 2.179, 13: 2.160,
    14: 2.145, 15: 2.131, 16: 2.120, 17: 2.110, 18: 2.101, 19: 2.093,
    20: 2.086, 21: 2.080, 22: 2.074, 23: 2.069, 24: 2.064, 25: 2.060,
    26: 2.056, 27: 2.052, 28: 2.048, 29: 2.045, 30: 2.042,
}


def mean(values: list[float]) -> float:
    return sum(values) / len(values) if values else math.nan


def sample_sd(values: list[float]) -> float:
    if len(values) < 2:
        return 0.0
    average = mean(values)
    return math.sqrt(sum((value - average) ** 2 for value in values) / (len(values) - 1))


def confidence_interval(values: list[float]) -> tuple[float, float]:
    if len(values) < 2:
        return math.nan, math.nan
    critical = T_CRIT_95.get(len(values) - 1, 1.96)
    half_width = critical * sample_sd(values) / math.sqrt(len(values))
    average = mean(values)
    return average - half_width, average + half_width


def parse_logs(state: dict[str, object]) -> tuple[dict[tuple[int, str], dict[str, object]], list[dict[str, object]], list[str]]:
    variant_names = {variant["name"] for variant in state["config"]["variants"]}
    rows: dict[tuple[int, str], dict[str, object]] = {}
    failures = []
    obligation_codes: list[str] = []
    for task_id, task in sorted(state["tasks"].items(), key=lambda item: item[1].get("seed", -1)):
        seed = int(task["seed"])
        log_path = Path(task.get("log", ""))
        if not log_path.is_file():
            continue
        for line in log_path.read_text(errors="replace").splitlines():
            parts = line.split()
            if len(parts) >= 5 and parts[0] == "variant" and parts[1] == "cases" and parts[2] == "D0":
                obligation_codes = parts[3:-1]
                continue
            if line.startswith("CANDIDATE_FAILED "):
                failures.append(line.removeprefix("CANDIDATE_FAILED "))
                continue
            if len(parts) < 5 or parts[0] not in variant_names:
                continue
            if not parts[1].isdigit() or not parts[2].isdigit() or parts[-1].count("/") != 1:
                continue
            if not obligation_codes or len(parts) != len(obligation_codes) + 4:
                continue
            row = {
                "seed": seed,
                "variant": parts[0],
                "cases": int(parts[1]),
                "d0": int(parts[2]),
                "obligations": {code: int(value) for code, value in zip(obligation_codes, parts[3:-1])},
                "attribute_support": parts[-1],
            }
            key = (seed, parts[0])
            if key in rows:
                raise ValueError(f"Duplicate result row for seed={seed}, variant={parts[0]}")
            rows[key] = row
    if not rows:
        raise ValueError("No result rows found. Check task logs and the resolver-config test output.")
    return rows, failures, obligation_codes


def write_csv(path: Path, fieldnames: list[str], records: list[dict[str, object]]) -> None:
    with path.open("w", newline="") as output:
        writer = csv.DictWriter(output, fieldnames=fieldnames)
        writer.writeheader()
        writer.writerows(records)


def main() -> int:
    parser = argparse.ArgumentParser(description="Report per-seed and paired config-sweep results.")
    parser.add_argument("run_dir", type=Path, help="Directory created by run_resolver_config_sweep.py")
    args = parser.parse_args()
    run_dir = args.run_dir.expanduser().resolve()
    state_path = run_dir / "task-state.json"
    if not state_path.is_file():
        raise ValueError(f"No task state found at {state_path}")
    state = json.loads(state_path.read_text())
    rows, failures, obligation_codes = parse_logs(state)
    baseline_name = state["config"]["baseline_variant"]
    variants = [variant["name"] for variant in state["config"]["variants"]]
    baseline_by_seed = {
        seed: row for (seed, variant), row in rows.items() if variant == baseline_name
    }

    per_seed_records = []
    for (seed, variant), row in sorted(rows.items()):
        record = {
            "seed": seed,
            "variant": variant,
            "cases": row["cases"],
            "D0": row["d0"],
            "D0_per_case": row["d0"] / row["cases"] if row["cases"] else math.nan,
            "attribute_support": row["attribute_support"],
        }
        record.update({f"obligation_{code}": row["obligations"][code] for code in obligation_codes})
        per_seed_records.append(record)
    per_seed_fields = ["seed", "variant", "cases", "D0", "D0_per_case"] + [
        f"obligation_{code}" for code in obligation_codes
    ] + ["attribute_support"]
    per_seed_path = run_dir / "per-seed-results.csv"
    write_csv(per_seed_path, per_seed_fields, per_seed_records)

    paired_records = []
    for variant in variants:
        paired = [
            (row, baseline_by_seed[seed])
            for (seed, candidate), row in rows.items()
            if candidate == variant and seed in baseline_by_seed
        ]
        deltas = [row["d0"] - baseline["d0"] for row, baseline in paired]
        lower, upper = confidence_interval(deltas)
        missing = sorted(
            {
                code
                for row, baseline in paired
                for code in obligation_codes
                if baseline["obligations"][code] > 0 and row["obligations"][code] == 0
            }
        )
        candidate_failures = sum(f"variant={variant} " in failure for failure in failures)
        paired_records.append(
            {
                "variant": variant,
                "n_paired_seeds": len(paired),
                "mean_cases": round(mean([row["cases"] for row, _ in paired]), 3),
                "mean_D0": round(mean([row["d0"] for row, _ in paired]), 3),
                "mean_D0_per_schema": round(mean([row["d0"] / state["config"]["schemas"] for row, _ in paired]), 4),
                "mean_D0_per_case": round(mean([row["d0"] / row["cases"] for row, _ in paired]), 5),
                "paired_delta_D0": round(mean(deltas), 3),
                "ci95_low": round(lower, 3) if math.isfinite(lower) else "",
                "ci95_high": round(upper, 3) if math.isfinite(upper) else "",
                "baseline_obligations_preserved": bool(paired) and not missing,
                "missing_baseline_obligations": ";".join(missing),
                "candidate_failures": candidate_failures,
            }
        )
    paired_path = run_dir / "paired-results.csv"
    write_csv(paired_path, list(paired_records[0]), paired_records)

    pairwise_records = []
    for left, right in itertools.combinations(variants, 2):
        common_seeds = sorted(
            seed for seed in baseline_by_seed if (seed, left) in rows and (seed, right) in rows
        )
        differences = [rows[(seed, left)]["d0"] - rows[(seed, right)]["d0"] for seed in common_seeds]
        lower, upper = confidence_interval(differences)
        pairwise_records.append(
            {
                "left_variant": left,
                "right_variant": right,
                "n_paired_seeds": len(differences),
                "mean_delta_D0_left_minus_right": round(mean(differences), 3),
                "ci95_low": round(lower, 3) if math.isfinite(lower) else "",
                "ci95_high": round(upper, 3) if math.isfinite(upper) else "",
            }
        )
    pairwise_path = run_dir / "pairwise-results.csv"
    write_csv(
        pairwise_path,
        ["left_variant", "right_variant", "n_paired_seeds", "mean_delta_D0_left_minus_right", "ci95_low", "ci95_high"],
        pairwise_records,
    )

    failures_path = run_dir / "candidate-failures.txt"
    failures_path.write_text("\n".join(failures) + ("\n" if failures else ""))
    print(f"Parsed {len(rows)} per-seed results across {len(baseline_by_seed)} baseline seeds.")
    print(f"Per-seed results: {per_seed_path}")
    print(f"Paired baseline comparisons: {paired_path}")
    print(f"Pairwise candidate comparisons: {pairwise_path}")
    print(f"Candidate failures: {failures_path}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (OSError, RuntimeError, ValueError, json.JSONDecodeError, csv.Error) as error:
        print(f"Error: {error}", file=sys.stderr)
        raise SystemExit(1) from error
