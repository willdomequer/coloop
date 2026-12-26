"""Tool contracts: ToolSpec metadata, ToolContext, ToolResult, and the ``@tool`` decorator."""
from __future__ import annotations

import inspect
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Literal, get_type_hints

from pydantic import BaseModel

# agent: agent-level state (memory, todo, skills, clarify) — not workspace side effects
Capability = Literal["read", "write", "exec", "network", "external", "agent"]


@dataclass(slots=True)
class ToolSpec:
    name: str
    description: str
    args_model: type[BaseModel]
    capability: Capability = "read"
    parallel_safe: bool = True
    timeout_s: float = 60.0
    max_result_chars: int = 20_000
    interactive: bool = False
    agent_level: bool = False

    def json_schema(self) -> dict[str, Any]:
        return {
            "type": "function",
            "function": {
                "name": self.name,
                "description": self.description,
                "parameters": self.args_model.model_json_schema(),
            },
        }


@dataclass
class ToolContext:
    run_id: str
    session_id: str
    agent_id: str
    workspace: Path | None
    permission_mode: str = "auto"
    abort: Any = None
    emit: Callable[[Any], Awaitable[None]] | None = None
    extra: dict[str, Any] = field(default_factory=dict)


@dataclass(slots=True)
class ToolResult:
    call_id: str
    ok: bool
    content: str
    duration_ms: int = 0


Handler = Callable[[ToolContext, Any], Awaitable[str] | str]


class RegisteredTool:
    """A tool function bound to its spec."""

    def __init__(self, spec: ToolSpec, handler: Handler):
        self.spec = spec
        self.handler = handler

    def __call__(self, ctx: ToolContext, args: Any, **kwargs: Any) -> Awaitable[str] | str:
        if kwargs:
            return self.handler(ctx, args, **kwargs)
        return self.handler(ctx, args)


def tool(
    *,
    name: str,
    description: str,
    capability: Capability = "read",
    parallel_safe: bool | None = None,
    timeout_s: float = 60.0,
    max_result_chars: int = 20_000,
    interactive: bool = False,
    agent_level: bool = False,
):
    """Decorator registering an async/sync tool function.

    The handler signature is ``(ctx: ToolContext, args: <pydantic BaseModel>)``.
    """

    def deco(fn: Handler) -> RegisteredTool:
        sig = inspect.signature(fn)
        params = list(sig.parameters.values())
        if len(params) < 2:
            raise TypeError(f"tool {name!r} must accept (ctx, args)")
        try:
            hints = get_type_hints(fn)
        except Exception:  # noqa: BLE001 - fall back to raw annotations
            hints = {}
        args_model = hints.get(params[1].name, params[1].annotation)
        if not (isinstance(args_model, type) and issubclass(args_model, BaseModel)):
            raise TypeError(f"tool {name!r}: second parameter must be a pydantic BaseModel subclass")
        ps = parallel_safe if parallel_safe is not None else capability in ("read", "network")
        if capability in ("write", "exec"):
            ps = False
        spec = ToolSpec(
            name=name,
            description=description,
            args_model=args_model,
            capability=capability,
            parallel_safe=ps,
            timeout_s=timeout_s,
            max_result_chars=max_result_chars,
            interactive=interactive,
            agent_level=agent_level,
        )
        return RegisteredTool(spec, fn)

    return deco
