"""How the sweep coordinator reaches the machines that run seeds.

A worker is a name plus the absolute path of a checkout on some machine. The coordinator only needs
to run a shell command there and read files back, so everything environment-specific lives behind
`WorkerTransport`. `LocalTransport` runs workers on this machine, for example in separate git
worktrees. Other environments supply their own transport as a Python file that defines
`create_transport()`, selected with `--transport-module`.
"""

from __future__ import annotations

import shlex
import subprocess
from pathlib import Path
from typing import Any

from sweep_plugins import load_plugin, resolve_spec

Worker = dict[str, Any]


class WorkerTransport:
    """Runs shell commands on workers and keeps their connections healthy."""

    name = "base"
    # Whether `pause` can stop an idle worker so it stops costing resources.
    supports_pause = False

    def command(self, worker: Worker, shell_command: str) -> list[str]:
        """Return the argv that runs `shell_command` in a POSIX shell on `worker`."""
        raise NotImplementedError

    def probe(self, worker: Worker, timeout_seconds: int = 15) -> tuple[bool, str]:
        """Report whether the worker can currently run commands."""
        return self._run_quietly(worker, "true", timeout_seconds)

    def connect(self, worker: Worker, timeout_seconds: int = 120) -> tuple[bool, str]:
        """Re-establish a lost connection without restarting the worker."""
        return True, ""

    def restart(self, worker: Worker, timeout_seconds: int) -> tuple[bool, str]:
        """Restart an unreachable worker; transports that cannot do so report failure."""
        return False, f"{self.name} workers cannot be restarted"

    def pause(self, worker: Worker, timeout_seconds: int) -> tuple[bool, str]:
        return False, f"{self.name} workers cannot be paused"

    def is_transport_failure(self, output: str, return_code: int) -> bool:
        """Whether a failed command means the worker was unreachable, not that the task failed."""
        return False

    def run(self, worker: Worker, shell_command: str, timeout_seconds: int) -> subprocess.CompletedProcess[str]:
        # A new session keeps a background agent started by the command alive when the coordinator exits.
        return subprocess.run(
            self.command(worker, shell_command),
            capture_output=True,
            text=True,
            timeout=timeout_seconds,
            start_new_session=True,
        )

    def read_file(self, worker: Worker, path: str, timeout_seconds: int = 120) -> str | None:
        try:
            completed = self.run(worker, f"cat {shlex.quote(path)}", timeout_seconds)
        except (OSError, subprocess.TimeoutExpired):
            return None
        return completed.stdout if completed.returncode == 0 else None

    def recover(
        self,
        worker: Worker,
        restart_timeout_seconds: int = 900,
        force_restart: bool = False,
    ) -> tuple[bool, str]:
        """Bring a worker back to a state where it can run commands, escalating as needed."""
        if force_restart:
            restarted, detail = self.restart(worker, restart_timeout_seconds)
            if not restarted:
                return False, detail
            connected, connect_detail = self.connect(worker)
            healthy, probe_detail = self.probe(worker) if connected else (False, connect_detail)
            if healthy:
                return True, "worker restarted after transport loss"
            return False, f"worker restarted but control connection could not be restored: {probe_detail}"

        healthy, detail = self.probe(worker)
        if healthy:
            return True, "control connection healthy"

        connected, connect_detail = self.connect(worker)
        if connected:
            healthy, detail = self.probe(worker)
            if healthy:
                return True, "control connection restored"

        restarted, restart_detail = self.restart(worker, restart_timeout_seconds)
        if not restarted:
            return False, f"{restart_detail}; probe={detail}; connect={connect_detail}"

        connected, connect_detail = self.connect(worker)
        healthy, detail = self.probe(worker) if connected else (False, connect_detail)
        if healthy:
            return True, "worker restarted and control connection restored"
        return False, f"worker restarted but worker is still unavailable: {detail}"

    def _run_quietly(self, worker: Worker, shell_command: str, timeout_seconds: int) -> tuple[bool, str]:
        try:
            completed = self.run(worker, shell_command, timeout_seconds)
        except (OSError, subprocess.TimeoutExpired) as error:
            return False, str(error)
        detail = completed.stderr.strip() or completed.stdout.strip()
        return completed.returncode == 0, detail


class LocalTransport(WorkerTransport):
    """Workers are checkouts on this machine; commands run through a local shell."""

    name = "local"

    def command(self, worker: Worker, shell_command: str) -> list[str]:
        return ["bash", "-c", shell_command]

    def probe(self, worker: Worker, timeout_seconds: int = 15) -> tuple[bool, str]:
        checkout = Path(worker["checkout"])
        if not checkout.is_dir():
            return False, f"checkout does not exist: {checkout}"
        return True, "local checkout present"


BUILT_IN = "local"


def load_transport(spec: str | None) -> WorkerTransport:
    """Load the transport named by `spec`, else the checkout's site default, else `LocalTransport`. `local` forces the built-in."""
    resolved = resolve_spec(spec, "transport_module")
    if resolved is None or resolved == BUILT_IN:
        return LocalTransport()
    return load_plugin(Path(resolved), "create_transport", WorkerTransport, "Transport")
