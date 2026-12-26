"""Checkpoint compaction: cut points, summaries, auto trigger, overflow retry, persistence."""
from __future__ import annotations

from coloop.config import ColoopConfig
from coloop.core.compaction import (
    Checkpoint,
    CheckpointCompactor,
    checkpoint_block,
    find_cut,
    render_transcript,
)
from coloop.core.errors import ContextOverflowError
from coloop.core.loop import AgentLoop, RunContext
from coloop.llm.base import ChatRequest, FakeProvider, Provider, TextDelta
from coloop.llm.router import ModelRouter
from coloop.sessions.repo import SessionStore
from coloop.tools.registry import ToolRegistry


def _u(t):
    return {"role": "user", "content": t}


def _a(t):
    return {"role": "assistant", "content": t}


def _tool_pair(i):
    return [
        {"role": "assistant", "content": None, "tool_calls": [
            {"id": f"c{i}", "type": "function", "function": {"name": "exec", "arguments": '{"command":"ls"}'}}]},
        {"role": "tool", "tool_call_id": f"c{i}", "content": "out"},
    ]


def test_find_cut_lands_on_user_message():
    h = [_u("q1"), *_tool_pair(1), _a("a1"), _u("q2"), *_tool_pair(2), _a("a2"), _u("q3"), _a("a3")]
    cut = find_cut(h, 0, protect_last_n=2)
    assert h[cut]["role"] == "user" and cut == 8  # keeps q3/a3; never splits a tool pair
    assert find_cut(h, 0, protect_last_n=5) == 4  # q2 boundary


def test_find_cut_none_when_too_short_or_no_boundary():
    assert find_cut([_u("only")], 0, 20) is None
    assert find_cut([_u("q"), *_tool_pair(1), _a("a")], 0, 1) is None  # only boundary is index 0
    assert find_cut([_u("q1"), _a("a1"), _u("q2"), _a("a2")], 2, 20) is None  # nothing new beyond start


def test_render_transcript_truncates_tool_output():
    text = render_transcript([_u("hi"), *_tool_pair(1)[:1], {"role": "tool", "content": "x" * 5000}])
    assert "[user] hi" in text and "→ tool exec" in text and "…[truncated]" in text


def test_checkpoint_block():
    assert checkpoint_block(None) == ""
    assert "## 目标" in checkpoint_block(Checkpoint(2, "## 目标\nx"))


async def test_compactor_merges_previous_summary_and_guidance():
    p = FakeProvider([["## 目标\n新摘要"]])
    router = ModelRouter(primary=("f:m", p), fallback=[])
    h = [_u("q1"), _a("a1"), _u("q2"), _a("a2"), _u("q3"), _a("a3")]
    cp = await CheckpointCompactor(protect_last_n=2).compact(
        router, "m", h, previous=Checkpoint(2, "旧摘要"), guidance="保留数字")
    assert cp.covered == 4 and cp.summary == "## 目标\n新摘要"
    prompt = p.calls[0].messages[1]["content"]
    assert "旧摘要" in prompt and "保留数字" in prompt and "[user] q2" in prompt and "q1" not in prompt
    assert p.calls[0].tools is None


class Recording(Provider):
    """Answers summary requests with a fixed summary and chat requests with 'ok'."""

    def __init__(self, summary="## 已完成\n用户的幸运数字是 42"):
        self.summary = summary
        self.calls: list[ChatRequest] = []

    async def stream(self, req):
        self.calls.append(req)
        is_summary = req.messages and "compress a conversation" in str(req.messages[0].get("content"))
        yield TextDelta(self.summary if is_summary else "ok")


def _loop(provider, window=None, store=None, protect=2, threshold=0.75):
    cfg = ColoopConfig()
    cfg.context.window = window
    cfg.context.protect_last_n = protect
    cfg.context.compact_threshold = threshold
    return AgentLoop(ModelRouter(primary=("f:m", provider), fallback=[]), ToolRegistry(), __import__("pathlib").Path("."),
                     config=cfg, store=store)


async def test_auto_compaction_at_threshold_and_summary_reaches_model(tmp_path):
    store = SessionStore.open(tmp_path / "s.db")
    p = Recording()
    loop = _loop(p, window=100_000, store=store)
    rc = RunContext(run_id="", session_id="s1", workspace=tmp_path)
    for i in range(3):
        _ = [e async for e in loop.run(rc, f"第{i}轮：" + "很长的内容" * 200)]
    assert rc.checkpoint is None  # still far below the window
    loop.config.context.window = loop.context_tokens(rc) + 200  # next turn crosses 75%
    events = [e async for e in loop.run(rc, "我的幸运数字是多少？")]
    kinds = [e.kind for e in events]
    assert "context_compacted" in kinds and kinds[-1] == "run_finished"
    cc = next(e for e in events if e.kind == "context_compacted")
    assert cc.after_tokens < cc.before_tokens
    last_chat = p.calls[-1]
    assert "幸运数字是 42" in last_chat.messages[0]["content"]  # checkpoint in system prompt
    assert last_chat.messages[-1]["content"] == "我的幸运数字是多少？"
    assert len(rc.history) == 8  # raw transcript untouched
    assert store.latest_compaction("s1").coverage_to_seq == rc.checkpoint.covered
    assert rc.totals["compactions"] == 1


async def test_manual_compact_then_view_skips_covered(tmp_path):
    p = Recording("SUMMARY")
    loop = _loop(p, protect=2)
    rc = RunContext(run_id="", session_id="s", workspace=tmp_path)
    for t in ("a", "b", "c"):
        _ = [e async for e in loop.run(rc, t)]
    before = loop.context_tokens(rc)
    cp = await loop.compact(rc, guidance="简短")
    assert cp is not None and cp.covered == 4
    view = loop.build_view(rc)
    assert "SUMMARY" in view[0]["content"] and [m["content"] for m in view[1:]] == ["c", "ok"]
    assert loop.context_tokens(rc) < before + 50
    assert await loop.compact(rc) is None  # nothing new to fold


class OverflowOnce(Recording):
    def __init__(self):
        super().__init__("SUM")
        self.overflowed = False

    async def stream(self, req):
        is_summary = "compress a conversation" in str(req.messages[0].get("content"))
        if not is_summary and not self.overflowed and len(req.messages) > 5:
            self.overflowed = True
            self.calls.append(req)
            raise ContextOverflowError("maximum context length exceeded")
            yield  # pragma: no cover
        async for ev in super().stream(req):
            yield ev


async def test_context_overflow_compacts_and_retries(tmp_path):
    p = OverflowOnce()
    loop = _loop(p, protect=20)
    rc = RunContext(run_id="", session_id="s", workspace=tmp_path)
    for t in ("a", "b"):
        _ = [e async for e in loop.run(rc, t)]
    events = [e async for e in loop.run(rc, "c")]
    kinds = [e.kind for e in events]
    assert "context_compacted" in kinds and kinds[-1] == "run_finished"
    assert rc.checkpoint is not None


async def test_compaction_failure_does_not_kill_run(tmp_path):
    class BrokenSummary(Recording):
        async def stream(self, req):
            if "compress a conversation" in str(req.messages[0].get("content")):
                raise RuntimeError("summary model down")
            async for ev in super().stream(req):
                yield ev

    loop = _loop(BrokenSummary(), window=10, protect=1)  # always over threshold
    rc = RunContext(run_id="", session_id="s", workspace=tmp_path)
    for t in ("a", "b", "c"):
        events = [e async for e in loop.run(rc, t)]
        assert events[-1].kind == "run_finished"
    assert rc.checkpoint is None


def test_cjk_estimate_counts_one_token_per_char():
    from coloop.llm.tokens import estimate_tokens

    assert estimate_tokens("你好世界" * 100) == 400
    assert 25 <= estimate_tokens("hello world " * 10) <= 40


async def test_token_scale_learned_from_usage(tmp_path):
    from coloop.llm.base import Usage

    p = FakeProvider([[TextDelta("ok"), Usage(input_tokens=10_000, output_tokens=1)], ["ok"]])
    loop = _loop(p)
    rc = RunContext(run_id="", session_id="s", workspace=tmp_path)
    _ = [e async for e in loop.run(rc, "hi")]
    assert rc.token_scale == 4.0  # clamped
    assert loop.context_tokens(rc) > 4 * 100


async def test_compaction_runs_before_trim_would_drop_messages(tmp_path):
    """Even with a high threshold, history is summarized rather than silently trimmed."""
    p = Recording("## 已完成\n幸运数字 7319")
    loop = _loop(p, window=None, protect=2, threshold=0.99)
    rc = RunContext(run_id="", session_id="s", workspace=tmp_path)
    for t in ("幸运数字是 7319", "长文" * 300, "长文" * 300):
        _ = [e async for e in loop.run(rc, t)]
    loop.config.context.window = int(loop.context_tokens(rc) * 1.2)  # > threshold-free, but trim budget exceeded
    events = [e async for e in loop.run(rc, "幸运数字？")]
    assert "context_compacted" in [e.kind for e in events]
    assert "7319" in p.calls[-1].messages[0]["content"]


def test_summary_budget_scales_with_window():
    from coloop.core.compaction import summary_budget

    assert summary_budget(2400) == 300
    assert summary_budget(1_000_000) == 2000
    assert summary_budget(500) == 200
    assert summary_budget(None) == 2000


async def test_summary_request_is_uncapped_and_states_length_limit():
    p = FakeProvider([["短摘要"]])
    h = [_u("q1" * 50), _a("a1" * 50), _u("q2"), _a("a2")]
    cp = await CheckpointCompactor(protect_last_n=2).compact(ModelRouter(primary=("f:m", p), fallback=[]),
                                                             "m", h, window=2400)
    assert cp is not None
    req = p.calls[0]
    assert req.max_tokens is None and "under about 300 tokens" in req.messages[1]["content"]


async def test_summary_that_does_not_shrink_is_rejected():
    p = FakeProvider([["很长的摘要" * 500]])
    h = [_u("q1"), _a("a1"), _u("q2"), _a("a2")]
    assert await CheckpointCompactor(protect_last_n=2).compact(ModelRouter(primary=("f:m", p), fallback=[]),
                                                               "m", h) is None
