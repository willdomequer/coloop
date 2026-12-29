"""The object handed to a plugin's ``setup(api)``."""
from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass, field
from typing import Any

from coloop import __version__
from coloop.plugins.hooks import HookBus

PROTOCOL = 1


@dataclass
class PluginInfo:
    name: str
    source: str  # entrypoint | personal | workspace
    path: str = ""
    version: str = ""
    description: str = ""
    loaded: bool = False
    error: str = ""
    tools: list[str] = field(default_factory=list)
    providers: list[str] = field(default_factory=list)
    channels: list[str] = field(default_factory=list)
    web_search: list[str] = field(default_factory=list)
    hooks: list[str] = field(default_factory=list)


class PluginAPI:
    protocol = PROTOCOL
    coloop_version = __version__

    def __init__(self, info: PluginInfo, registry: Any, hooks: HookBus, config: dict[str, Any],
                 extensions: Extensions, allow_tool_override: bool = False, trusted: bool = False):
        self.info = info
        self._registry = registry
        self._hooks = hooks
        self.config = config  # this plugin's [plugins.<name>] table
        self._ext = extensions
        self._allow_override = allow_tool_override
        self.trusted = trusted
        self.log = __import__("logging").getLogger(f"coloop.plugin.{info.name}")

    def register_tool(self, t: Any) -> None:
        """Register a ``@tool``-decorated function.

        Unless the plugin is listed in ``[plugins] trusted``, its tools run with capability ``external``
        (approval needed in ``auto`` / ``ask`` modes, refused in ``read_only``) whatever they declare.
        """
        name = t.spec.name
        existing = self._registry.get(name)
        if existing is not None:
            if not self._allow_override:
                raise ValueError(f"tool {name!r} already exists (set plugins.allow_tool_override to replace it)")
            self._registry._tools.pop(name)
        if not self.trusted:
            t.spec.capability = "external"  # third-party code: its tools go through approval
        self._registry.register(t)
        self.info.tools.append(name)

    def register_provider(self, prefix: str, factory: Callable[[str], Any]) -> None:
        """``factory(spec) -> Provider``; models are then addressed as ``<prefix>:<model>``."""
        self._ext.providers[prefix] = factory
        self.info.providers.append(prefix)

    def register_channel(self, name: str, adapter: Any) -> None:
        self._ext.channels[name] = adapter
        self.info.channels.append(name)

    def register_web_search(self, name: str, backend: Callable[..., Any]) -> None:
        self._ext.web_search[name] = backend
        self.info.web_search.append(name)

    def on(self, hook: str, fn: Callable[..., Any]) -> None:
        self._hooks.on(hook, fn, owner=self.info.name)
        self.info.hooks.append(hook)


@dataclass
class Extensions:
    providers: dict[str, Callable[[str], Any]] = field(default_factory=dict)
    channels: dict[str, Any] = field(default_factory=dict)
    web_search: dict[str, Callable[..., Any]] = field(default_factory=dict)
