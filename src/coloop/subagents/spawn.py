"""delegate_task: run isolated child agents and return their results.

Isolation: each child gets its own session (``kind='subagent'``), an empty history (only the task text and
optional context), its own iteration budget and run id. It shares the parent's model router, storage,
memory and approval service, but:

* permission mode is the stricter of the parent's mode and ``ask`` (a child can never be looser);
* at the last allowed depth ``delegate_task`` is removed from its tools (no unbounded recursion);
* ≤ ``max_parallel`` children per call, ≤ ``max_global`` children process-wide, ``timeout_s`` each.

Child events are forwarded to the parent's ``emit`` callback tagged with ``parent_run_id`` / ``depth``.
"""
from __future__ import annotations

import asyncio
import uuid
from dataclasses import dataclass
from typing import Any

from pydantic import BaseModel, Field

from coloop.core.events import RunFailed, RunFinished
from coloop.tools.base import ToolContext, tool
from coloop.tools.registry import ToolRegistry

MODE_ORDER = ("read_only", "ask", "auto", "full")


def stricter(a: str, b: str) -> str:
    ia = MODE_ORDER.index(a) if a in MODE_ORDER else 1
    ib = MODE_ORDER.index(b) if b in MODE_ORDER else 1
    return MODE_ORDER[min(ia, ib)]


@dataclass
class SubResult:
    task: str
    ok: bool
    summary: str
    session_id: str
    turns: int = 0
    input_tokens: int = 0
    output_tokens: int = 0


class SubagentManager:
    def __init__(self, *, max_depth: int = 2, max_parallel: int = 4, max_global: int = 8,
                 max_turns: int = 15, timeout_s: float = 600.0, child_mode_cap: str = "ask"):
        self.max_depth = max_depth
        self.max_parallel = max_parallel
        self.max_turns = max_turns
        self.timeout_s = timeout_s
        self.child_mode_cap = child_mode_cap
        self._global = asyncio.Semaphore(max_global)
        self.max_global = max_global
        self.active = 0
        self.peak = 0
        self.parents: dict[str, str] = {}  # child session -> parent session

    def root_session(self, session_id: str) -> str:
        """The top-level session a (possibly nested) sub-agent works for — where approvals must surface."""
        seen = set()
        while session_id in self.parents and session_id not in seen:
            seen.add(session_id)
            session_id = self.parents[session_id]
        return session_id

    def child_registry(self, parent: ToolRegistry, depth: int) -> ToolRegistry:
        reg = ToolRegistry()
        for name in parent.names():
            if name == "delegate_task" and depth >= self.max_depth:
                continue
            if name == "clarify":  # nobody is there to answer a child's question
                continue
            t = parent.get(name)
            if t is not None:
                reg.register(t)
        return reg

    async def run_many(self, parent_loop: Any, ctx: ToolContext, tasks: list[str], context: str = "",
                       model: str | None = None) -> list[SubResult]:
        depth = int(ctx.extra.get("depth", 0)) + 1
        sem = asyncio.Semaphore(self.max_parallel)

        async def one(i: int, task: str) -> SubResult:
            async with sem, self._global:
                self.active += 1
                self.peak = max(self.peak, self.active)
                try:
                    return await self._run_child(parent_loop, ctx, task, context, model, depth, i)
                finally:
                    self.active -= 1

        return list(await asyncio.gather(*(one(i, t) for i, t in enumerate(tasks))))

    async def _run_child(self, parent_loop: Any, ctx: ToolContext, task: str, context: str,
                         model: str | None, depth: int, index: int) -> SubResult:
        from coloop.core.loop import AgentLoop, RunContext

        child = AgentLoop(
            router=parent_loop.router, registry=self.child_registry(parent_loop.registry, depth),
            workspace=parent_loop.workspace, prompt_builder=None, config=parent_loop.config,
            store=parent_loop.store, approvals=parent_loop.approvals, memory=parent_loop.memory,
            skills=parent_loop.skills,
        )
        child.meter = parent_loop.meter  # usage rolls up into the parent's totals
        child._metered = parent_loop._metered
        child.cron, child.subagents, child.hooks = parent_loop.cron, self, parent_loop.hooks
        child.prompt_builder.extra_context = (
            "# Sub-agent\nYou are a sub-agent working on ONE delegated task for a parent agent. "
            "Do the task with your tools, then reply with a concise, self-contained result (facts, file paths, "
            "numbers). Nobody will read your intermediate text; nobody can answer questions."
        )
        sid = f"sub-{uuid.uuid4().hex[:12]}"
        self.parents[sid] = ctx.session_id
        if child.store is not None:
            child.store.ensure_session(sid, workspace=parent_loop.workspace, title=f"↳ {task[:50]}",
                                       kind="subagent", key=f"parent:{ctx.session_id}")
        rc = RunContext(run_id="", session_id=sid, workspace=parent_loop.workspace,
                        permission_mode=stricter(ctx.permission_mode, self.child_mode_cap),
                        max_turns=self.max_turns, model_override=model)
        original_services = child._services

        def services(rc_: Any, untrusted: bool) -> dict[str, Any]:
            s = original_services(rc_, untrusted)
            s["depth"] = depth
            return s

        child._services = services  # type: ignore[method-assign]
        prompt = task if not context else f"{task}\n\nContext from the parent agent:\n{context}"
        emit = ctx.extra.get("emit")
        summary, ok, usage = "", False, {}
        try:
            async with asyncio.timeout(self.timeout_s):
                async for ev in child.run(rc, prompt, abort=ctx.abort):
                    if emit is not None:
                        await emit(ev, {"parent_run_id": ctx.run_id, "depth": depth, "task_index": index,
                                        "task": task[:80], "session_id": sid})
                    if isinstance(ev, RunFinished):
                        ok, summary, usage = True, ev.text, ev.usage
                    elif isinstance(ev, RunFailed):
                        summary = f"failed: {ev.error}"
                    elif ev.kind == "run_aborted":
                        summary = "aborted"
        except TimeoutError:
            summary = f"timed out after {self.timeout_s:.0f}s"
        return SubResult(task, ok, summary, sid, usage.get("turns", 0), usage.get("input_tokens", 0),
                         usage.get("output_tokens", 0))


class DelegateArgs(BaseModel):
    tasks: list[str] = Field(description="independent, self-contained tasks; each runs in its own sub-agent",
                             min_length=1, max_length=8)
    context: str = Field("", description="optional shared context (facts, paths) every sub-agent needs")
    model: str | None = Field(None, description="optional model override for the sub-agents")


@tool(
    name="delegate_task",
    description=("Delegate independent sub-tasks to isolated sub-agents that run in parallel (each has its own "
                 "context and tools, no access to this conversation). Use for parallel research / multi-file "
                 "work; give each task everything it needs. Returns each sub-agent's final result."),
    capability="agent",
    parallel_safe=False,
    timeout_s=3600,
    max_result_chars=40_000,
)
async def delegate_task(ctx: ToolContext, args: DelegateArgs) -> str:
    mgr: SubagentManager | None = ctx.extra.get("subagents")
    parent = ctx.extra.get("loop")
    if mgr is None or parent is None:
        return "error: sub-agents are not available"
    depth = int(ctx.extra.get("depth", 0))
    if depth >= mgr.max_depth:
        return f"error: maximum delegation depth ({mgr.max_depth}) reached; do the task yourself"
    tasks = [t for t in args.tasks if t.strip()]
    results = await mgr.run_many(parent, ctx, tasks, args.context, args.model)
    out = []
    for i, r in enumerate(results, 1):
        status = "ok" if r.ok else "FAILED"
        out.append(f"## Sub-task {i} [{status}] {r.task[:100]}\n(session {r.session_id[:16]} · {r.turns} turns)\n"
                   f"{r.summary}")
    return "\n\n".join(out)
