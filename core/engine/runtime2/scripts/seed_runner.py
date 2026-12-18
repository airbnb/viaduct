"""How one sweep seed is executed.

`GradleSeedRunner` runs the sweep experiment through this project's Gradle build. Another build
system supplies its own `SeedRunner` as a Python file that defines `create_runner()`, selected with
`--runner-module`.
"""

from __future__ import annotations

import os
from dataclasses import dataclass, field
from pathlib import Path

from sweep_plugins import load_plugin, resolve_spec

SWEEP_TEST_CLASS = "viaduct.engine.runtime2.resolution.ResolverConfigSweepExperimentTest"
GRADLE_TASK = ":core:engine:runtime2:rfc271CoverageExperiments"


@dataclass(frozen=True)
class SeedCommand:
    argv: list[str]
    cwd: Path
    env: dict[str, str] = field(default_factory=dict)


def sweep_environment(manifest: dict[str, object], seed: int) -> dict[str, str]:
    """The variables the sweep test reads."""
    variants = "|".join(f"{variant['name']}={variant['overrides']}" for variant in manifest["variants"])
    return {
        "VIADUCT_RUNTIME2_SWEEP_SUITE": str(manifest["suite"]),
        "VIADUCT_RUNTIME2_SWEEP_SCHEMAS": str(manifest["schemas"]),
        "VIADUCT_RUNTIME2_SWEEP_QUERIES_PER_SCHEMA": str(manifest["queries_per_schema"]),
        "VIADUCT_RUNTIME2_SWEEP_SEED": str(seed),
        "VIADUCT_RUNTIME2_SWEEP_BASELINE_VARIANT": str(manifest["baseline_variant"]),
        "VIADUCT_RUNTIME2_SWEEP_VARIANTS": variants,
    }


class SeedRunner:
    """Builds the command that runs the sweep test for one seed."""

    name = "base"
    # Whether the build system enforces the per-seed time limit itself.
    enforces_timeout = False

    def validate_checkout(self, root: Path, workdir: Path) -> None:
        """Raise ValueError if the checkout cannot run the sweep. `workdir` is the scripts' directory in it."""

    def command(self, root: Path, workdir: Path, manifest: dict[str, object], seed: int, timeout_seconds: int) -> SeedCommand:
        raise NotImplementedError


class GradleSeedRunner(SeedRunner):
    name = "gradle"

    def _gradlew(self, root: Path, workdir: Path) -> Path | None:
        for directory in (workdir, *workdir.parents):
            candidate = directory / "gradlew"
            if candidate.is_file():
                return candidate
            if directory == root:
                break
        return None

    def validate_checkout(self, root: Path, workdir: Path) -> None:
        if self._gradlew(root, workdir) is None:
            raise ValueError(f"No gradlew found between {workdir} and {root}; the sweep needs the Viaduct Gradle build")

    def command(self, root: Path, workdir: Path, manifest: dict[str, object], seed: int, timeout_seconds: int) -> SeedCommand:
        gradlew = self._gradlew(root, workdir)
        if gradlew is None:
            raise ValueError(f"No gradlew found between {workdir} and {root}")
        # --info streams the test's standard output into the seed log, where the runner reads it.
        argv = [str(gradlew), GRADLE_TASK, "--tests", SWEEP_TEST_CLASS, "--info", "--console=plain"]
        return SeedCommand(argv=argv, cwd=gradlew.parent, env={**os.environ, **sweep_environment(manifest, seed)})


BUILT_IN = "gradle"


def load_seed_runner(spec: str | None) -> SeedRunner:
    """Load the runner named by `spec`, else the checkout's site default, else Gradle. `gradle` forces the built-in."""
    resolved = resolve_spec(spec, "runner_module")
    if resolved is None or resolved == BUILT_IN:
        return GradleSeedRunner()
    return load_plugin(Path(resolved), "create_runner", SeedRunner, "Seed runner")
