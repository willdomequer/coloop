"""Hook bus: plugins observe or intervene at fixed points. A failing hook never breaks a run."""
from __future__ import annotations

import inspect
import logging
from collections import defaultdict
from collections.abc import Callable
from typing import Any

log = logging.getLogger("coloop.plugins")

HOOKS = (
    "before_model_resolve",  # (ctx) -> {"model": "provider:model"} | None
    "before_prompt_build",   # (ctx) -> {"prepend"|"append": str} | None
    "before_tool_call",      # (tool, args, ctx) -> {"block": True, "reason": str} | {"args": {...}} | None
    "after_tool_call",       # (tool, args, result, ok, ctx) -> {"result": str} | None
    "message_received",      # (text, ctx) -> {"text": str} | {"cancel": True} | None
    "message_sending",       # (text, ctx) -> {"text": str} | {"cancel": True} | None
    "agent_end",             # (summary dict, ctx) -> None
    "session_start", "session_end",
    "gateway_start", "gateway_stop",
)


class HookBus:
    def __init__(self) -> None:
        self._hooks: dict[str, list[tuple[str, Callable[..., Any]]]] = defaultdict(list)
        self.errors: list[str] = []

    def on(self, name: str, fn: Callable[..., Any], owner: str = "?") -> None:
        if name not in HOOKS:
            raise ValueError(f"unknown hook {name!r}; available: {', '.join(HOOKS)}")
        self._hooks[name].append((owner, fn))

    def has(self, name: str) -> bool:
        return bool(self._hooks.get(name))

    def count(self) -> int:
        return sum(len(v) for v in self._hooks.values())

    async def call(self, name: str, *args: Any) -> list[tuple[str, Any]]:
        """Run every handler; returns [(owner, result)] for non-None results. Exceptions are logged."""
        out = []
        for owner, fn in list(self._hooks.get(name, ())):
            try:
                r = fn(*args)
                if inspect.isawaitable(r):
                    r = await r
            except Exception as exc:  # noqa: BLE001 - isolation: a plugin bug means "no intervention"
                msg = f"hook {name} of plugin {owner} failed: {type(exc).__name__}: {exc}"
                log.warning(msg)
                self.errors.append(msg)
                continue
            if r is not None:
                out.append((owner, r))
        return out
