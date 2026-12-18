"""Run with `python3 -m unittest test_seed_runner` from this directory."""

from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

import run_resolver_config_sweep_queue as queue
import sweep_plugins
from seed_runner import GRADLE_TASK, GradleSeedRunner, load_seed_runner
from worker_transport import LocalTransport, load_transport

MANIFEST = {
    "suite": "s",
    "schemas": 2,
    "queries_per_schema": 3,
    "baseline_variant": "base",
    "variants": [{"name": "base", "overrides": ""}, {"name": "q", "overrides": "queryFieldCount:2..8"}],
}


class GradleSeedRunnerTest(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.workdir = self.root / "a" / "scripts"
        self.workdir.mkdir(parents=True)

    def test_runs_the_sweep_experiment_with_the_manifest_in_the_environment(self) -> None:
        (self.root / "a" / "gradlew").write_text("")
        command = GradleSeedRunner().command(self.root, self.workdir, MANIFEST, 7, 0)
        self.assertEqual(str(self.root / "a" / "gradlew"), command.argv[0])
        self.assertIn(GRADLE_TASK, command.argv)
        self.assertEqual(self.root / "a", command.cwd)
        self.assertEqual("7", command.env["VIADUCT_RUNTIME2_SWEEP_SEED"])
        self.assertEqual("base=|q=queryFieldCount:2..8", command.env["VIADUCT_RUNTIME2_SWEEP_VARIANTS"])
        self.assertEqual("base", command.env["VIADUCT_RUNTIME2_SWEEP_BASELINE_VARIANT"])

    def test_rejects_a_checkout_without_gradlew(self) -> None:
        with self.assertRaises(ValueError):
            GradleSeedRunner().validate_checkout(self.root, self.workdir)

    def test_module_without_create_runner_is_rejected(self) -> None:
        module = self.root / "bad.py"
        module.write_text("x = 1\n")
        with self.assertRaises(ValueError):
            load_seed_runner(module)

    def test_runner_module_is_addressed_inside_each_workers_checkout(self) -> None:
        options = {"runner_module_spec": "tools/r.py"}
        self.assertEqual(["--runner-module", "/remote/tools/r.py"], queue.runner_module_args(options, Path("/remote")))
        self.assertEqual([], queue.runner_module_args({}, Path("/remote")))
        self.assertEqual(["--runner-module", "gradle"], queue.runner_module_args({"runner_module_spec": "gradle"}, Path("/remote")))


class SiteDefaultsTest(unittest.TestCase):
    def setUp(self) -> None:
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.dir = Path(directory.name)
        original = sweep_plugins.SITE_DEFAULTS
        self.addCleanup(setattr, sweep_plugins, "SITE_DEFAULTS", original)
        sweep_plugins.SITE_DEFAULTS = self.dir / "site-defaults.json"
        (self.dir / "my_runner.py").write_text(
            "from seed_runner import SeedRunner\n"
            "class R(SeedRunner):\n    name = 'site'\n"
            "def create_runner():\n    return R()\n"
        )
        (self.dir / "my_transport.py").write_text(
            "from worker_transport import WorkerTransport\n"
            "class T(WorkerTransport):\n    name = 'site'\n"
            "def create_transport():\n    return T()\n"
        )

    def write_defaults(self) -> None:
        sweep_plugins.SITE_DEFAULTS.write_text('{"runner_module": "my_runner.py", "transport_module": "my_transport.py"}')

    def test_built_ins_apply_without_a_defaults_file(self) -> None:
        self.assertIsInstance(load_seed_runner(None), GradleSeedRunner)
        self.assertIsInstance(load_transport(None), LocalTransport)

    def test_site_defaults_apply_when_nothing_is_passed(self) -> None:
        self.write_defaults()
        self.assertEqual("site", load_seed_runner(None).name)
        self.assertEqual("site", load_transport(None).name)

    def test_built_in_names_override_site_defaults(self) -> None:
        self.write_defaults()
        self.assertIsInstance(load_seed_runner("gradle"), GradleSeedRunner)
        self.assertIsInstance(load_transport("local"), LocalTransport)

    def test_an_explicit_module_overrides_site_defaults(self) -> None:
        self.write_defaults()
        other = self.dir / "other_runner.py"
        other.write_text((self.dir / "my_runner.py").read_text().replace("'site'", "'other'"))
        self.assertEqual("other", load_seed_runner(str(other)).name)


if __name__ == "__main__":
    unittest.main()
