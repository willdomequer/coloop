"""Tool execution: parallel-safe batching, ordering, timeouts, truncation."""
from __future__ import annotations

import asyncio
import inspect
import json
import time
from typing import Any

from pydantic import ValidationError

from coloop.core.errors import ToolTimeout
from coloop.tools.approval import ApprovalService
from coloop.tools.base import ToolContext, ToolResult
from coloop.tools.registry import ToolRegistry

_TRUNCATION_NOTE = "\n… [truncated]"


class ToolExecutor:
    def __init__(
        self,
        registry: ToolRegistry,
        default_timeout: float = 300.0,
        max_parallel: int = 8,
        approvals: ApprovalService | None = None,
        hooks: Any = None,
    ):
        self.registry = registry
        self.hooks = hooks
        self.approvals = approvals
        self.default_timeout = default_timeout
        self.max_parallel = max_parallel

    async def run_batch(self, calls: list[dict[str, Any]], ctx: ToolContext) -> list[ToolResult]:
        """Execute a batch of tool calls, preserving call order in the results."""
        results: list[ToolResult | None] = [None] * len(calls)
        parallel_indices: list[int] = []

        for i, call in enumerate(calls):
            t = self.registry.get(call["name"])
            if t is not None and t.spec.parallel_safe and not t.spec.interactive:
                parallel_indices.append(i)
            else:
                results[i] = await self._run_one(call, ctx)

        if parallel_indices:
            sem = asyncio.Semaphore(self.max_parallel)

            async def _guarded(i: int) -> None:
                async with sem:
                    results[i] = await self._run_one(calls[i], ctx)

            await asyncio.gather(*[_guarded(i) for i in parallel_indices])

        return [r for r in results if r is not None]

    async def _run_one(self, call: dict[str, Any], ctx: ToolContext) -> ToolResult:
        timing = {"start": time.monotonic()}
        res = await self._run_one_inner(call, ctx, timing)
        res.duration_ms = int((time.monotonic() - timing["start"]) * 1000)
        return res

    async def _run_one_inner(self, call: dict[str, Any], ctx: ToolContext, timing: dict[str, float]) -> ToolResult:
        call_id = str(call.get("id", ""))
        name = call.get("name", "")
        t = self.registry.get(name)
        if t is None:
            return ToolResult(call_id, False, f"unknown tool: {name}. Available: {', '.join(self.registry.names())}")

        try:
            args = t.spec.args_model.model_validate(call.get("arguments") or {})
        except ValidationError as exc:
            return ToolResult(call_id, False, f"invalid arguments: {exc}")

        if self.hooks is not None and self.hooks.has("before_tool_call"):
            for owner, r in await self.hooks.call("before_tool_call", name, args.model_dump(), ctx):
                if isinstance(r, dict) and r.get("block"):
                    return ToolResult(call_id, False, f"blocked by plugin {owner}: {r.get('reason', 'no reason given')}")
                if isinstance(r, dict) and isinstance(r.get("args"), dict):
                    try:
                        args = t.spec.args_model.model_validate(r["args"])
                    except ValidationError as exc:
                        return ToolResult(call_id, False, f"plugin {owner} produced invalid arguments: {exc}")

        if self.approvals is not None:  # human time spent approving is not part of the tool timeout
            outcome = await self.approvals.authorize(t.spec, args.model_dump(), ctx, call_id)
            if not outcome.allowed:
                return ToolResult(call_id, False, outcome.message)
            timing["start"] = time.monotonic()  # time spent waiting for a human is not tool time

        timeout = min(t.spec.timeout_s, self.default_timeout) if t.spec.timeout_s else self.default_timeout
        try:
            out = t(ctx, args)
            if inspect.isawaitable(out):
                out = await asyncio.wait_for(out, timeout=timeout)
            else:
                out = await asyncio.wait_for(asyncio.to_thread(lambda: out), timeout=timeout)  # pragma: no cover
            content = out if isinstance(out, str) else json.dumps(out, ensure_ascii=False, default=str)
            if self.hooks is not None and self.hooks.has("after_tool_call"):
                for _owner, r in await self.hooks.call("after_tool_call", name, args.model_dump(), content, True, ctx):
                    if isinstance(r, dict) and isinstance(r.get("result"), str):
                        content = r["result"]
            return ToolResult(call_id, True, _truncate(content, t.spec.max_result_chars))
        except TimeoutError:
            return ToolResult(call_id, False, f"tool timeout after {timeout:g}s: {name}")
        except ToolTimeout as exc:
            return ToolResult(call_id, False, f"tool timeout: {exc}")
        except Exception as exc:  # noqa: BLE001 - tool errors are returned to the model
            return ToolResult(call_id, False, f"error: {type(exc).__name__}: {exc}")


def _truncate(content: str, limit: int) -> str:
    if limit is None or len(content) <= limit:
        return content
    keep = max(0, limit - len(_TRUNCATION_NOTE))
    return content[:keep] + _TRUNCATION_NOTE
