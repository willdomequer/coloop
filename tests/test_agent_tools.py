"""session_search, todo, clarify."""
from __future__ import annotations

from coloop.core.loop import AgentLoop, RunContext
from coloop.llm.base import FakeProvider, ToolCallFinished
from coloop.llm.router import ModelRouter
from coloop.sessions.repo import SessionStore
from coloop.tools.base import ToolContext
from coloop.tools.builtin import agent, register_all
from coloop.tools.registry import ToolRegistry


def _store(tmp_path):
    s = SessionStore.open(tmp_path / "s.db")
    s.ensure_session("old", title="上周的讨论")
    s.append("old", {"role": "user", "content": "我们的项目代号是蓝鲸"}, run_id="r0")
    s.append("old", {"role": "assistant", "content": "好的，蓝鲸项目已记下"}, run_id="r0")
    s.ensure_session("cur", title="现在")
    s.append("cur", {"role": "user", "content": "上次说的蓝鲸是什么？"}, run_id="r1")
    return s


def _ctx(store, session="cur", run="r1"):
    return ToolContext(run_id=run, session_id=session, agent_id="main", workspace=None, extra={"store": store})


async def test_session_search_finds_other_sessions_and_skips_current_question(tmp_path):
    s = _store(tmp_path)
    out = await agent.session_search(_ctx(s), agent.SessionSearchArgs(query="蓝鲸"))
    assert "我们的项目代号是«蓝鲸»" in out and "上周的讨论" in out
    assert "上次说的" not in out  # the question being asked right now is excluded
    out = await agent.session_search(_ctx(s), agent.SessionSearchArgs(query="蓝鲸", scope="current"))
    assert out.startswith("no past messages")
    out = await agent.session_search(_ctx(s, run="other"), agent.SessionSearchArgs(query="蓝鲸", scope="current"))
    assert "(this session)" in out


async def test_session_search_multi_term_and_disabled(tmp_path):
    s = _store(tmp_path)
    assert "«蓝鲸»项目已«记下»" in await agent.session_search(_ctx(s), agent.SessionSearchArgs(query="蓝鲸 记下"))
    assert (await agent.session_search(_ctx(None), agent.SessionSearchArgs(query="x"))).startswith("error")


async def test_todo_replaces_and_renders(tmp_path):
    rc = RunContext(run_id="", session_id="s")
    ctx = ToolContext(run_id="r", session_id="s", agent_id="main", workspace=None, extra={"rc": rc})
    out = await agent.todo(ctx, agent.TodoArgs(items=[
        agent.TodoItem(content="读代码", status="completed"),
        agent.TodoItem(content="写测试", status="in_progress"),
        agent.TodoItem(content="提交"),
    ]))
    assert out == "☑ 读代码\n◐ 写测试\n☐ 提交\n(1/3 done)"
    assert await agent.todo(ctx, agent.TodoArgs()) == out  # read-only call
    assert len(rc.todos) == 3


async def test_clarify_with_and_without_handler():
    async def ask(q, opts):
        assert q == "用哪个数据库？" and opts == ["pg", "mysql"]
        return "pg"

    ctx = ToolContext(run_id="r", session_id="s", agent_id="main", workspace=None, extra={"clarify": ask})
    args = agent.ClarifyArgs(question="用哪个数据库？", options=["pg", "mysql"])
    assert await agent.clarify(ctx, args) == "User answered: pg"
    ctx.extra = {}
    assert "not available" in await agent.clarify(ctx, args)


async def test_clarify_through_loop_uses_loop_handler(tmp_path):
    reg = ToolRegistry()
    register_all(reg)
    p = FakeProvider([[ToolCallFinished("c1", "clarify", {"question": "目标分支？"})], ["好的，用 main"]])
    loop = AgentLoop(ModelRouter(primary=("f:m", p), fallback=[]), reg, tmp_path)

    async def ask(q, opts):
        return "main"

    loop.clarify_handler = ask
    rc = RunContext(run_id="", session_id="s", workspace=tmp_path)
    events = [e async for e in loop.run(rc, "合并一下")]
    assert next(e for e in events if e.kind == "tool_finished").result_preview == "User answered: main"
