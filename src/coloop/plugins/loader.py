"""Plugin discovery and loading.

Sources, in order: ``coloop.plugins`` entry points → ``~/.coloop/plugins/<name>/plugin.py`` →
``<workspace>/.coloop/plugins/<name>/plugin.py``. A later source with the same name is skipped
(first wins). Each plugin module exports ``setup(api)`` and may set ``REQUIRES_COLOOP = ">=0.1,<0.2"``,
``NAME``, ``VERSION``, ``DESCRIPTION``. Load failures are recorded, never raised.
"""
from __future__ import annotations

import importlib.util
import logging
import sys
from dataclasses import dataclass, field
from importlib.metadata import entry_points
from pathlib import Path
from types import ModuleType
from typing import Any

from coloop import __version__
from coloop.plugins.api import Extensions, PluginAPI, PluginInfo
from coloop.plugins.hooks import HookBus

log = logging.getLogger("coloop.plugins")
ENTRY_POINT_GROUP = "coloop.plugins"


def _vt(v: str) -> tuple[int, ...]:
    return tuple(int(x) for x in v.split(".") if x.isdigit())


def version_ok(spec: str, version: str = __version__) -> bool:
    """Tiny range check: comma-separated clauses of >=, >, <=, <, ==."""
    cur = _vt(version)
    for clause in (c.strip() for c in spec.split(",") if c.strip()):
        for op in (">=", "<=", "==", ">", "<"):
            if clause.startswith(op):
                want = _vt(clause[len(op):].strip())
                ok = {">=": cur >= want, "<=": cur <= want, "==": cur == want, ">": cur > want, "<": cur < want}[op]
                if not ok:
                    return False
                break
        else:
            return False
    return True


@dataclass
class PluginManager:
    hooks: HookBus = field(default_factory=HookBus)
    ext: Extensions = field(default_factory=Extensions)
    plugins: list[PluginInfo] = field(default_factory=list)

    def discover(self, home: Path, workspace: Path | None) -> list[tuple[PluginInfo, Any]]:
        found: list[tuple[PluginInfo, Any]] = []
        seen: set[str] = set()
        try:
            eps = list(entry_points(group=ENTRY_POINT_GROUP))
        except Exception:  # noqa: BLE001
            eps = []
        for ep in eps:
            if ep.name not in seen:
                seen.add(ep.name)
                found.append((PluginInfo(ep.name, "entrypoint", ep.value), ep))
        for source, root in (("personal", home / "plugins"),
                             ("workspace", (workspace / ".coloop" / "plugins") if workspace else None)):
            if root is None or not root.is_dir():
                continue
            for d in sorted(p for p in root.iterdir() if (p / "plugin.py").is_file()):
                if d.name in seen:
                    continue
                seen.add(d.name)
                found.append((PluginInfo(d.name, source, str(d / "plugin.py")), d / "plugin.py"))
        return found

    def load_all(self, registry: Any, home: Path, workspace: Path | None, config: dict[str, Any] | None = None,
                 enabled: list[str] | None = None, disabled: list[str] | None = None,
                 allow_tool_override: bool = False, trusted: list[str] | None = None) -> list[PluginInfo]:
        config = config or {}
        for info, target in self.discover(home, workspace):
            if (enabled is not None and info.name not in enabled) or info.name in (disabled or []):
                info.error = "disabled"
                self.plugins.append(info)
                continue
            try:
                module = target.load() if not isinstance(target, Path) else _import_file(info.name, target)
                setup = module if callable(module) and not isinstance(module, ModuleType) else getattr(module, "setup", None)
                if setup is None:
                    raise RuntimeError("plugin has no setup(api) function")
                req = getattr(module, "REQUIRES_COLOOP", None)
                if req and not version_ok(req):
                    raise RuntimeError(f"requires coloop {req}, running {__version__}")
                info.version = str(getattr(module, "VERSION", "") or "")
                info.description = str(getattr(module, "DESCRIPTION", "") or (module.__doc__ or "").strip().split("\n")[0])
                setup(PluginAPI(info, registry, self.hooks, dict(config.get(info.name) or {}), self.ext,
                                allow_tool_override, trusted=info.name in (trusted or [])))
                info.loaded = True
            except Exception as exc:  # noqa: BLE001 - a broken plugin never blocks startup
                info.error = f"{type(exc).__name__}: {exc}"
                log.warning("plugin %s failed to load: %s", info.name, info.error)
                for name in info.tools:  # roll back half-registered tools
                    registry._tools.pop(name, None)
                info.tools.clear()
            self.plugins.append(info)
        return self.plugins


def _import_file(name: str, path: Path) -> ModuleType:
    mod_name = f"coloop_plugin_{name.replace('-', '_')}"
    spec = importlib.util.spec_from_file_location(mod_name, path)
    if spec is None or spec.loader is None:
        raise ImportError(f"cannot import {path}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[mod_name] = module
    spec.loader.exec_module(module)
    return module
