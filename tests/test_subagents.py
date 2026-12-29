"""delegate_task: isolation, depth limit, concurrency caps, events, permission narrowing."""
from __future__ import annotations

import asyncio

from coloop.core.events import SubagentEvent
from coloop.core.loop import AgentLoop, RunContext
from coloop.llm.base import FakeProvider, TextDelta, ToolCallFinished
from coloop.llm.router import ModelRouter
from coloop.sessions.repo import SessionStore
from coloop.subagents.spawn import SubagentManager, stricter
from coloop.tools.approval import ApprovalService
from coloop.tools.builtin import register_all
from coloop.tools.registry import ToolRegistry


class Routed(FakeProvider):
    """Answers by inspecting the request: parent vs. child, so parallel children don't race a shared script."""

    def __init__(self, handler, delay=0.0):
        super().__init__([])
        self.handler = handler
        self.delay = delay
        self.active = 0
        self.peak = 0

    async def stream(self, req):
        self.calls.append(req)
        self.active += 1
        self.peak = max(self.peak, self.active)
        try:
            await asyncio.sleep(self.delay)
            for ev in self.handler(req):
                yield ev
        finally:
            self.active -= 1


def _is_child(req):
    return "You are a sub-agent" in req.messages[0]["content"]


def _loop(tmp_path, provider, mgr=None, store=True):
    reg = ToolRegistry()
    register_all(reg, delegate=True)
    st = SessionStore.open(tmp_path / "s.db") if store else None
    loop = AgentLoop(ModelRouter(primary=("f:m", provider), fallback=[]), reg, tmp_path, store=st,
                     approvals=ApprovalService(store=st))
    loop.subagents = mgr or SubagentManager()
    return loop


def _has_result(req):
    return any(m.get("role") == "tool" for m in req.messages)


async def test_delegate_runs_children_isolated_and_returns_in_order(tmp_path):
    def handler(req):
        if _is_child(req):
            task = req.messages[-1]["content"]
            yield TextDelta(f"result for {task}")
        elif _has_result(req):
            yield TextDelta("all done")
        else:
            yield ToolCallFinished("d1", "delegate_task", {"tasks": ["count A", "count B"], "context": "dir=/x"})

    p = Routed(handler)
    loop = _loop(tmp_path, p)
    rc = RunContext(run_id="", session_id="parent", workspace=tmp_path)
    await loop.run(rc, "secret parent context").__anext__()  # start
    events = [e async for e in loop.run(RunContext(run_id="", session_id="p2", workspace=tmp_path), "do both")]
    tool_end = next(e for e in events if e.kind == "tool_finished")
    assert "Sub-task 1 [ok] count A" in tool_end.result_preview and "Sub-task 2 [ok]" in tool_end.result_preview
    assert events[-1].text == "all done"
    children = [r for r in p.calls if _is_child(r)]
    assert len(children) == 2
    for r in children:  # no parent history leaks into a child
        assert not any("secret parent context" in str(m.get("content")) or m.get("content") == "do both"
                       for m in r.messages)
        assert "Context from the parent agent:\ndir=/x" in r.messages[-1]["content"]
    kinds = loop.store.conn.execute("SELECT kind, key FROM sessions WHERE id LIKE 'sub-%'").fetchall()
    assert len(kinds) == 2 and all(k["kind"] == "subagent" and k["key"] == "parent:p2" for k in kinds)


async def test_child_events_are_forwarded_with_parent_meta(tmp_path):
    def handler(req):
        if _is_child(req):
            yield TextDelta("child says hi")
        elif _has_result(req):
            yield TextDelta("ok")
        else:
            yield ToolCallFinished("d1", "delegate_task", {"tasks": ["t1"]})

    loop = _loop(tmp_path, Routed(handler))
    events = [e async for e in loop.run(RunContext(run_id="", session_id="p", workspace=tmp_path), "go")]
    subs = [e for e in events if isinstance(e, SubagentEvent)]
    assert {e.event.kind for e in subs} >= {"run_started", "message_delta", "run_finished"}
    meta = subs[0].meta
    assert meta["depth"] == 1 and meta["task_index"] == 0 and meta["parent_run_id"] == subs[0].run_id
    # order: tool_started, then child events, then tool_finished
    kinds = [e.kind for e in events]
    assert kinds.index("tool_started") < kinds.index("subagent_event") < kinds.index("tool_finished")


async def test_depth_limit_removes_delegate_at_max_depth(tmp_path):
    seen_tools = []

    def handler(req):
        names = [t["function"]["name"] if "function" in t else t.get("name") for t in (req.tools or [])]
        if _is_child(req):
            task = next(m["content"] for m in req.messages if m["role"] == "user")
            seen_tools.append((task, names))
            if "delegate_task" in names and not _has_result(req):
                yield ToolCallFinished("d2", "delegate_task", {"tasks": ["grandchild"]})
            else:
                yield TextDelta("leaf")
        elif _has_result(req):
            yield TextDelta("root done")
        else:
            yield ToolCallFinished("d1", "delegate_task", {"tasks": ["child"]})

    loop = _loop(tmp_path, Routed(handler), SubagentManager(max_depth=2))
    events = [e async for e in loop.run(RunContext(run_id="", session_id="p", workspace=tmp_path), "go")]
    assert events[-1].text == "root done"
    child = [n for t, n in seen_tools if t == "child"]
    grandchild = [n for t, n in seen_tools if t == "grandchild"]
    assert child and all("delegate_task" in n for n in child)  # depth-1 child may delegate once more
    assert grandchild and all("delegate_task" not in n for n in grandchild)  # depth-2 grandchild may not
    depths = {e.meta["depth"] for e in events if isinstance(e, SubagentEvent)}
    assert depths == {1}  # grandchild events surface through the child's tool… nested inside depth-1 stream


async def test_parallel_and_global_caps(tmp_path):
    def handler(req):
        if _is_child(req):
            yield TextDelta("x")
        elif _has_result(req):
            yield TextDelta("done")
        else:
            yield ToolCallFinished("d1", "delegate_task", {"tasks": [f"t{i}" for i in range(7)]})

    p = Routed(handler, delay=0.05)
    mgr = SubagentManager(max_parallel=3, max_global=8)
    loop = _loop(tmp_path, p, mgr)
    events = [e async for e in loop.run(RunContext(run_id="", session_id="p", workspace=tmp_path), "go")]
    assert events[-1].text == "done"
    assert mgr.peak == 3  # never more than max_parallel per call
    mgr2 = SubagentManager(max_parallel=4, max_global=2)
    p2 = Routed(handler, delay=0.05)
    loop2 = _loop(tmp_path / "b", p2, mgr2, store=False)
    (tmp_path / "b").mkdir(exist_ok=True)
    _ = [e async for e in loop2.run(RunContext(run_id="", session_id="p", workspace=tmp_path), "go")]
    assert mgr2.peak == 2  # global cap wins


async def test_child_permission_is_narrowed_and_timeout(tmp_path):
    victim = tmp_path / "v.txt"
    victim.write_text("x")

    def handler(req):
        if _is_child(req):
            if _has_result(req):
                yield TextDelta("could not delete")
            else:
                yield ToolCallFinished("c1", "exec", {"command": "ls"})
        elif _has_result(req):
            yield TextDelta("done")
        else:
            yield ToolCallFinished("d1", "delegate_task", {"tasks": ["list files"]})

    asked = []

    async def handler_approve(req):
        asked.append(req.command)
        return "deny"

    loop = _loop(tmp_path, Routed(handler))
    loop.approvals.handler = handler_approve
    rc = RunContext(run_id="", session_id="p", workspace=tmp_path, permission_mode="full")
    _ = [e async for e in loop.run(rc, "go")]
    assert asked == ["ls"]  # parent is `full`, but the child runs at `ask` → even `ls` needs approval
    assert stricter("full", "ask") == "ask" and stricter("read_only", "ask") == "read_only"

    def slow(req):
        if _is_child(req):
            yield TextDelta("late")
        elif _has_result(req):
            yield TextDelta("parent continues")
        else:
            yield ToolCallFinished("d1", "delegate_task", {"tasks": ["slow"]})

    p = Routed(slow, delay=0.3)
    loop2 = _loop(tmp_path / "c", p, SubagentManager(timeout_s=0.1), store=False)
    events = [e async for e in loop2.run(RunContext(run_id="", session_id="p", workspace=tmp_path), "go")]
    tool_end = next(e for e in events if e.kind == "tool_finished")
    assert "FAILED" in tool_end.result_preview and "timed out" in tool_end.result_preview


async def test_delegate_refused_at_max_depth_directly(tmp_path):
    from coloop.subagents.spawn import DelegateArgs, delegate_task
    from coloop.tools.base import ToolContext

    loop = _loop(tmp_path, Routed(lambda r: iter([TextDelta("x")])), SubagentManager(max_depth=1))
    ctx = ToolContext(run_id="r", session_id="s", agent_id="main", workspace=tmp_path,
                      extra={"subagents": loop.subagents, "loop": loop, "depth": 1})
    assert "maximum delegation depth" in await delegate_task(ctx, DelegateArgs(tasks=["x"]))
