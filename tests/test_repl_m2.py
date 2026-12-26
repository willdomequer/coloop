"""REPL M2: /memory, /skills, clarify prompt, todo checklist rendering."""
from __future__ import annotations

import asyncio

from rich.console import Console

import coloop.tui.repl as repl_mod
from coloop.core.loop import AgentLoop
from coloop.llm.base import FakeProvider, ToolCallFinished
from coloop.llm.router import ModelRouter
from coloop.memory.store import MemoryStore
from coloop.skills.loader import SkillRegistry
from coloop.tools.builtin import register_all
from coloop.tools.registry import ToolRegistry
from coloop.tui.repl import Repl


def _repl(tmp_path, script=()):
    reg = ToolRegistry()
    register_all(reg, memory=True, skills=True)
    mem = MemoryStore(tmp_path / "home" / "memory")
    skills = SkillRegistry(tmp_path, tmp_path / "home")
    loop = AgentLoop(ModelRouter(primary=("hunyuan:hy4", FakeProvider(list(script))), fallback=[]), reg, tmp_path,
                     memory=mem, skills=skills)
    r = Repl(loop, tmp_path, "hunyuan:hy4")
    r.console = Console(record=True, width=140, color_system=None)
    r.interactive = False
    r._rc = r._new_session()
    return r


def _out(r):
    return r.console.export_text(clear=False)


def test_memory_command_empty_list_and_forget(tmp_path):
    r = _repl(tmp_path)
    r._cmd_memory("")
    assert "还没有任何记忆" in _out(r)
    m = r.loop.memory
    m.add("user", "偏好黑色主题", origin="owner")
    m.add("memory", "网页说法", origin="untrusted")
    m.add("daily", "今天的笔记", origin="agent")
    r._cmd_memory("")
    out = _out(r)
    assert "USER.md 用户画像" in out and "偏好黑色主题" in out and "网页说法 · untrusted" in out
    assert "daily/ 每日笔记 1 条" in out and "owner 1 · agent 1 · untrusted 1" in out
    r._rc.memory_snapshot = "old"
    r._cmd_memory(" forget untrusted")
    assert "已删除 1 条来源为 untrusted" in _out(r) and r._rc.memory_snapshot is None
    r._cmd_memory(" forget nonsense")
    assert "用法" in _out(r)


def test_skills_command_lists_and_resets_snapshot(tmp_path):
    r = _repl(tmp_path)
    d = tmp_path / "home" / "skills" / "commit-msg"
    d.mkdir(parents=True)
    (d / "SKILL.md").write_text("---\nname: commit-msg\ndescription: team commit format\n---\nbody\n")
    r._rc.skills_snapshot = "stale"
    r._cmd_skills()
    out = _out(r)
    assert "commit-msg personal  team commit format" in out and "write-skill builtin" in out
    assert r._rc.skills_snapshot is None


async def test_clarify_non_interactive_and_picker(tmp_path, monkeypatch):
    r = _repl(tmp_path)
    assert await r._clarify("用哪个库？", ["pg"]) is None
    assert "? 用哪个库？" in _out(r)
    r.interactive = True

    class Picker:
        def __init__(self, title, rows, initial, **kw):
            assert [x.label for x in rows] == ["pg", "mysql", "其他…"]

        async def run_async(self):
            return 1

    monkeypatch.setattr(repl_mod, "build_picker_app", Picker)
    assert await r._clarify("用哪个库？", ["pg", "mysql"]) == "mysql"

    async def typed():
        return "sqlite"

    r._ask_text = typed
    assert await r._clarify("用哪个库？", []) == "sqlite"
    assert "→ sqlite" in _out(r)


async def test_todo_rendered_as_checklist(tmp_path):
    items = [{"content": "读代码", "status": "completed"}, {"content": "写测试", "status": "in_progress"}]
    r = _repl(tmp_path, [[ToolCallFinished("c1", "todo", {"items": items})], ["完成"]])
    await r._run_one(r._rc, "做事", asyncio.Event())
    out = _out(r)
    assert "⏺ todo" in out and "☑ 读代码" in out and "◐ 写测试" in out and "(1/2 done)" in out
    assert '"items"' not in out  # raw JSON args are not shown


def test_repl_installs_clarify_handler(tmp_path):
    r = _repl(tmp_path)
    assert r.loop.clarify_handler == r._clarify
