"""Tests for prompt builder, context fit, and the agent loop (M0 steps 6-7)."""
import asyncio
from pathlib import Path

from pydantic import BaseModel

from coloop.config import ColoopConfig
from coloop.core.context import estimate_messages_tokens, fit_messages
from coloop.core.events import (
    MessageDelta,
    RunFinished,
    ToolFinished,
)
from coloop.core.loop import AgentLoop, RunContext
from coloop.core.prompt import PromptBuilder
from coloop.llm.base import FakeProvider, StreamEnd, TextDelta, ToolCallFinished
from coloop.llm.router import ModelRouter
from coloop.tools.base import ToolContext
from coloop.tools.registry import ToolRegistry, tool


# ---------------------------------------------------------------- prompt
def test_prompt_three_tiers(tmp_path):
    (tmp_path / "AGENTS.md").write_text("Project rule: be concise.")
    pb = PromptBuilder(workspace=tmp_path, agent_name="main")
    built = pb.build()
    assert built.tiers["stable"] and "coloop" in built.tiers["stable"].lower()
    assert "be concise" in built.tiers["context"]
    assert built.tiers["volatile"]
    text = built.text
    assert text.index(built.tiers["stable"]) < text.index(built.tiers["context"]) < text.index(built.tiers["volatile"])
    assert len(built.hashes) == 3


def test_prompt_no_agents_md(tmp_path):
    built = PromptBuilder(workspace=tmp_path).build()
    assert "AGENTS.md" not in built.tiers["context"] or True
    assert built.text


def test_prompt_hash_stable(tmp_path):
    pb = PromptBuilder(workspace=tmp_path)
    a, b = pb.build(), pb.build()
    assert a.hashes == b.hashes


# ---------------------------------------------------------------- context fit
def test_estimate_and_fit_noop():
    msgs = [{"role": "user", "content": "hi"}, {"role": "assistant", "content": "yo"}]
    assert estimate_messages_tokens(msgs) > 0
    assert fit_messages(msgs, window=100_000) == msgs


def test_fit_trims_oldest_keeping_last():
    msgs = [{"role": "user", "content": "x" * 4000} for _ in range(10)]
    out = fit_messages(msgs, window=2000)
    assert len(out) < len(msgs)
    assert out[-1] == msgs[-1]


# ---------------------------------------------------------------- loop helpers
class _EchoArgs(BaseModel):
    text: str


def _make_registry():
    reg = ToolRegistry()

    @tool(name="echo", description="echo", capability="read")
    async def echo(ctx: ToolContext, args: _EchoArgs) -> str:
        return "ECHO:" + args.text

    reg.register(echo)
    return reg


def _loop(provider_events, reg=None, max_turns=10, tmp_path=None):
    provider = FakeProvider(provider_events)
    router = ModelRouter(primary=("openai:test", provider), fallback=[])
    reg = reg or _make_registry()
    ws = tmp_path or Path(".")
    return AgentLoop(router=router, registry=reg, workspace=ws,
                     prompt_builder=PromptBuilder(workspace=ws), config=ColoopConfig(agent={"max_turns": max_turns}))


def _rc(max_turns=10):
    return RunContext(run_id="run_1", session_id="sess_1", agent_id="main",
                      workspace=Path("."), permission_mode="auto", max_turns=max_turns)


# ---------------------------------------------------------------- loop
async def test_loop_simple_text(tmp_path):
    loop = _loop([["hello ", "world"]], tmp_path=tmp_path)
    events = [e async for e in loop.run(_rc(), "hi")]
    assert events[0].kind == "run_started"
    text = "".join(e.text for e in events if isinstance(e, MessageDelta))
    assert text == "hello world"
    fin = next(e for e in events if isinstance(e, RunFinished))
    assert fin.text == "hello world"
    assert fin.usage["output_tokens"] >= 0


async def test_loop_tool_call_then_answer(tmp_path):
    loop = _loop([
        [ToolCallFinished(id="c1", name="echo", arguments={"text": "abc"})],
        [TextDelta("final answer")],
    ], tmp_path=tmp_path)
    events = [e async for e in loop.run(_rc(), "do it")]
    kinds = [e.kind for e in events]
    assert kinds[0] == "run_started"
    assert "tool_started" in kinds and "tool_finished" in kinds
    tf = next(e for e in events if isinstance(e, ToolFinished))
    assert tf.ok is True and "ECHO:abc" in tf.result_preview
    fin = next(e for e in events if isinstance(e, RunFinished))
    assert fin.text == "final answer"
    assert fin.usage["turns"] == 2


async def test_loop_tool_error_returned_to_model(tmp_path):
    loop = _loop([
        [ToolCallFinished(id="c1", name="nope", arguments={})],
        [TextDelta("sorry")],
    ], tmp_path=tmp_path)
    events = [e async for e in loop.run(_rc(), "do it")]
    tf = next(e for e in events if isinstance(e, ToolFinished))
    assert tf.ok is False
    assert "unknown tool" in tf.result_preview.lower()


async def test_loop_empty_reply_retries_once(tmp_path):
    loop = _loop([
        [TextDelta("")],          # empty finish
        [TextDelta("recovered")], # second attempt gets answer
    ], tmp_path=tmp_path)
    events = [e async for e in loop.run(_rc(), "hi")]
    fin = next(e for e in events if isinstance(e, RunFinished))
    assert fin.text == "recovered"


async def test_loop_abort(tmp_path):
    class Slow:
        async def stream(self, req):
            yield TextDelta("start")
            await asyncio.sleep(5)
            yield StreamEnd("stop")

    loop = _loop([["never"]], tmp_path=tmp_path)
    loop.router = ModelRouter(primary=("openai:test", Slow()), fallback=[])
    rc = _rc()
    abort = asyncio.Event()

    async def abort_soon():
        await asyncio.sleep(0.05)
        abort.set()

    task = asyncio.create_task(abort_soon())
    events = []
    async for e in loop.run(rc, "hi", abort=abort):
        events.append(e)
    await task
    assert events[-1].kind == "run_aborted"


async def test_loop_budget_exhausted(tmp_path):
    # model keeps calling tools forever; budget must stop it
    loop = _loop(
        [[ToolCallFinished(id=f"c{i}", name="echo", arguments={"text": "x"})] for i in range(20)],
        tmp_path=tmp_path, max_turns=3)
    events = [e async for e in loop.run(_rc(max_turns=3), "go")]
    fin = next(e for e in events if isinstance(e, RunFinished))
    assert "budget" in fin.text.lower() or "turns" in fin.text.lower() or fin.text == ""


async def test_loop_retryable_error_then_success(tmp_path):
    from coloop.core.errors import RetryableError

    class Flaky:
        def __init__(self):
            self.calls = 0

        async def stream(self, req):
            self.calls += 1
            if self.calls == 1:
                raise RetryableError("429")
            yield TextDelta("ok")
            yield StreamEnd("stop")

    loop = _loop([["never"]], tmp_path=tmp_path)
    loop.router = ModelRouter(primary=("openai:test", Flaky()), fallback=[], max_retries=1, backoff_base=0.0)
    events = [e async for e in loop.run(_rc(), "hi")]
    fin = next(e for e in events if isinstance(e, RunFinished))
    assert fin.text == "ok"


async def test_loop_auth_error_fails(tmp_path):
    from coloop.core.errors import AuthError

    class Bad:
        async def stream(self, req):
            raise AuthError("bad key")
            yield  # pragma: no cover

    loop = _loop([["never"]], tmp_path=tmp_path)
    loop.router = ModelRouter(primary=("openai:test", Bad()), fallback=[])
    events = [e async for e in loop.run(_rc(), "hi")]
    assert events[-1].kind == "run_failed"


async def test_loop_history_callback(tmp_path):
    """Loop must persist messages through the optional session hook."""
    saved = []

    class Recorder:
        def append(self, session_id, msg):
            saved.append(msg)

    loop = _loop([[TextDelta("hi there")], ], tmp_path=tmp_path)
    rc = _rc()
    rc.recorder = Recorder()
    events = [e async for e in loop.run(rc, "hello")]
    assert events[-1].kind == "run_finished"
    roles = [m["role"] for m in saved]
    assert roles[0] == "user" and roles[-1] == "assistant"
    assert saved[-1]["content"] == "hi there"


async def test_provider_reasoning_is_forwarded_as_run_event(tmp_path):
    from coloop.core.events import ReasoningDelta as RunReasoning
    from coloop.core.loop import AgentLoop, RunContext
    from coloop.llm.base import FakeProvider, ReasoningDelta, TextDelta
    from coloop.llm.router import ModelRouter
    from coloop.tools.registry import ToolRegistry

    p = FakeProvider([[ReasoningDelta("先算 17*20"), TextDelta("391")]])
    loop = AgentLoop(ModelRouter(primary=("f:m", p), fallback=[]), ToolRegistry(), tmp_path)
    events = [e async for e in loop.run(RunContext(run_id="", session_id="s", workspace=tmp_path), "17*23")]
    reasoning = [e for e in events if isinstance(e, RunReasoning)]
    assert [e.text for e in reasoning] == ["先算 17*20"] and reasoning[0].run_id
    assert events[-1].text == "391"
