"""REPL M1 commands: approvals prompt, /permissions, /resume, /compact, /usage."""
from __future__ import annotations

from rich.console import Console

import coloop.tui.repl as repl_mod
from coloop.config import ColoopConfig
from coloop.core.loop import AgentLoop
from coloop.llm.base import ChatRequest, FakeProvider, Provider, TextDelta
from coloop.llm.router import ModelRouter
from coloop.sessions.repo import SessionStore
from coloop.tools.approval import ALLOW_ONCE, ALLOW_SESSION, DENY, ApprovalRequest, ApprovalService
from coloop.tools.registry import ToolRegistry
from coloop.tui.repl import Repl


class Echo(Provider):
    """Summaries → fixed text; chats → 'reply N'."""

    def __init__(self):
        self.calls: list[ChatRequest] = []

    async def stream(self, req):
        self.calls.append(req)
        if "compress a conversation" in str(req.messages[0].get("content")):
            yield TextDelta("## 已完成\n摘要内容")
        else:
            yield TextDelta(f"reply {len(self.calls)}")


def _repl(tmp_path, provider=None, store=True):
    cfg = ColoopConfig()
    cfg.context.protect_last_n = 2
    st = SessionStore.open(tmp_path / "state.db") if store else None
    loop = AgentLoop(ModelRouter(primary=("hunyuan:hy4", provider or Echo()), fallback=[]), ToolRegistry(),
                     tmp_path, config=cfg, store=st, approvals=ApprovalService())
    r = Repl(loop, tmp_path, "hunyuan:hy4", provider_factory=lambda s: FakeProvider([]))
    r.console = Console(record=True, width=120, color_system=None)
    r.interactive = False
    r._rc = r._new_session()
    return r


def _out(r):
    return r.console.export_text(clear=False)


async def _say(r, text):
    import asyncio

    await r._run_one(r._rc, text, asyncio.Event())


def _req(rule="rm"):
    return ApprovalRequest(id="1", run_id="r", session_id="s", call_id="c", tool="exec", rule=rule,
                           reason="删除文件：a.txt", command="rm a.txt")


async def test_repl_registers_itself_as_approval_handler(tmp_path):
    r = _repl(tmp_path)
    assert r.loop.approvals.handler == r._approve


async def test_approve_non_interactive_denies_and_shows_command(tmp_path):
    r = _repl(tmp_path)
    assert await r._approve(_req()) == DENY
    out = _out(r)
    assert "需要确认" in out and "rm a.txt" in out and "删除文件" in out


async def test_approve_picker_maps_choices(tmp_path, monkeypatch):
    r = _repl(tmp_path)
    r.interactive = True
    for idx, expected in ((0, ALLOW_ONCE), (1, ALLOW_SESSION), (2, DENY), (None, DENY)):

        class Picker:
            def __init__(self, title, rows, initial, **kw):
                assert [row.label for row in rows] == ["允许本次", "本会话内允许同类操作", "拒绝"]
                assert "rm" in rows[1].meta

            async def run_async(self, _idx=idx):
                return _idx

        monkeypatch.setattr(repl_mod, "build_picker_app", Picker)
        assert await r._approve(_req()) == expected


async def test_permissions_switch_applies_to_next_run(tmp_path):
    r = _repl(tmp_path)
    await r._cmd_permissions(" ask")
    assert r.permission_mode == "ask" and r._rc.permission_mode == "ask"
    await r._cmd_permissions(" bogus")
    assert "未知权限模式" in _out(r) and r.permission_mode == "ask"
    await r._cmd_permissions("")
    assert "● ask" in _out(r)


async def test_permissions_default_saves_config(tmp_path):
    from coloop.config import load_config

    r = _repl(tmp_path)
    await r._cmd_permissions(" read-only --default")
    assert load_config().permissions.mode == "read_only"


async def test_resume_restores_transcript_and_checkpoint(tmp_path):
    r = _repl(tmp_path)
    await _say(r, "我叫小林")
    await _say(r, "第二句")
    await _say(r, "第三句")
    assert await r.loop.compact(r._rc) is not None
    old_id = r._rc.session_id
    r._rc = r._new_session()  # like /new
    await r._cmd_resume(old_id[:6])
    rc = r._rc
    assert rc.session_id == old_id and len(rc.history) == 6
    assert rc.checkpoint is not None and rc.checkpoint.summary.startswith("## 已完成")
    assert rc.totals["runs"] == 3 and rc.totals["compactions"] == 1
    out = _out(r)
    assert "已恢复会话" in out and "我叫小林" in out and "含压缩摘要" in out
    # the next turn sees the restored context
    await _say(r, "我叫什么？")
    last = r.loop.router.primary[1].calls[-1].messages
    assert "摘要内容" in last[0]["content"] and last[-1]["content"] == "我叫什么？"


async def test_resume_list_and_errors(tmp_path):
    r = _repl(tmp_path)
    await r._cmd_resume("")
    assert "没有可恢复的历史会话" in _out(r)
    await _say(r, "hello world")
    r._rc = r._new_session()
    await r._cmd_resume("")
    assert "hello world" in _out(r) and "/resume <会话ID前缀>" in _out(r)
    await r._cmd_resume("zzzz")
    assert "找不到会话" in _out(r)


async def test_resume_without_store(tmp_path):
    r = _repl(tmp_path, store=False)
    await r._cmd_resume("")
    assert "会话存储未启用" in _out(r)


async def test_compact_command(tmp_path):
    r = _repl(tmp_path)
    await r._cmd_compact("")
    assert "没有可压缩的内容" in _out(r)
    for t in ("a", "b", "c"):
        await _say(r, t)
    await r._cmd_compact(" 只保留结论")
    assert "已压缩" in _out(r) and "前 4 条消息并入摘要" in _out(r)
    summary_req = r.loop.router.primary[1].calls[-1]
    assert "只保留结论" in summary_req.messages[1]["content"]


async def test_usage_command(tmp_path):
    r = _repl(tmp_path)
    await _say(r, "hi")
    r._cmd_usage()
    out = _out(r)
    assert "hunyuan:hy4" in out and "1 次 / 1 轮" in out and "上下文占用" in out and "75% 时自动压缩" in out


async def test_auto_compaction_notice_printed(tmp_path):
    r = _repl(tmp_path)
    for t in ("a" * 300, "b" * 300):
        await _say(r, t)
    r.loop.config.context.window = r.loop.context_tokens(r._rc) + 20
    await _say(r, "c")
    assert "上下文已自动压缩" in _out(r)


def test_completer_offers_permission_modes(tmp_path):
    from prompt_toolkit.completion import CompleteEvent
    from prompt_toolkit.document import Document

    r = _repl(tmp_path)
    got = [c.text for c in r._completer.get_completions(Document("/permissions a"), CompleteEvent())]
    assert got == ["ask", "auto"]
