"""Central tool registry."""
from __future__ import annotations

from typing import Any

from coloop.tools.base import RegisteredTool, ToolSpec, tool

__all__ = ["ToolRegistry", "tool"]


class ToolRegistry:
    def __init__(self) -> None:
        self._tools: dict[str, RegisteredTool] = {}

    def register(self, t: RegisteredTool) -> None:
        if not isinstance(t, RegisteredTool):
            raise TypeError("register() expects a @tool-decorated function")
        name = t.spec.name
        if name in self._tools:
            raise ValueError(f"tool {name!r} is already registered")
        self._tools[name] = t

    def get(self, name: str) -> RegisteredTool | None:
        return self._tools.get(name)

    def names(self) -> list[str]:
        return list(self._tools)

    def specs(self) -> list[ToolSpec]:
        return [t.spec for t in self._tools.values()]

    def schemas(self) -> list[dict[str, Any]]:
        return [t.spec.json_schema() for t in self._tools.values()]
