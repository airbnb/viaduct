"""Loads the environment-specific pieces of a sweep from a Python file given on the command line."""

from __future__ import annotations

import importlib.util
from pathlib import Path
import json
from typing import Any, Callable


def load_plugin(path: Path, factory_name: str, expected_type: type, description: str) -> Any:
    """Call `factory_name()` in the module file at `path` and check that it returns `expected_type`."""
    module_path = path.expanduser().resolve()
    if not module_path.is_file():
        raise ValueError(f"{description} module does not exist: {module_path}")
    spec = importlib.util.spec_from_file_location(f"sweep_plugin_{module_path.stem}", module_path)
    if spec is None or spec.loader is None:
        raise ValueError(f"Cannot load {description} module: {module_path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    factory: Callable[[], Any] | None = getattr(module, factory_name, None)
    if not callable(factory):
        raise ValueError(f"{description} module must define {factory_name}(): {module_path}")
    plugin = factory()
    if not isinstance(plugin, expected_type):
        raise ValueError(f"{factory_name}() must return a {expected_type.__name__}: {module_path}")
    return plugin


# Optional file that sets where this checkout runs sweeps by default, for example a build system or a pool of
# remote workers. It sits in an `_infra` directory that the public export leaves out, so it is absent there.
SITE_DEFAULTS = Path(__file__).resolve().parent.parent / "_infra" / "sweep" / "site-defaults.json"


def resolve_spec(explicit: str | None, key: str) -> str | None:
    """The module to load for `key` (`runner_module` or `transport_module`): the command-line value, else the site default.

    A site default is a path relative to the defaults file. Returns None when neither is set.
    """
    if explicit:
        return explicit
    if not SITE_DEFAULTS.is_file():
        return None
    configured = json.loads(SITE_DEFAULTS.read_text()).get(key)
    return str((SITE_DEFAULTS.parent / configured).resolve()) if configured else None
