"""Esc interrupt: key parsing, terminal watcher, and aborting runs mid-stream / mid-tool."""
from __future__ import annotations

import asyncio
import os
import pty
import termios
import time

import pytest

from coloop.core.loop import AgentLoop, RunContext
from coloop.llm.base import ChatRequest, FakeProvider, Provider, TextDelta, ToolCallFinished
from coloop.llm.router import ModelRouter
from coloop.tools.builtin import shell
from coloop.tools.registry import ToolRegistry
from coloop.tui.keys import EscWatcher, has_bare_escape


def _mode(fd):
    """Terminal attrs minus PENDIN, a status bit macOS sets on its own after mode changes."""
    attrs = termios.tcgetattr(fd)
    attrs[3] &= ~getattr(termios, "PENDIN", 0)
    return attrs[:6]


@pytest.mark.parametrize("data,expected", [
    (b"\x1b", True),
    (b"abc\x1b", True),
    (b"\x1b\x1b", True),
    (b"\x1b[A", False),   # up arrow
    (b"\x1bOP", False),   # F1
    (b"hello", False),
    (b"\x1b[B\x1b", True),
])
def test_has_bare_escape(data, expected):
    assert has_bare_escape(data) is expected


async def test_watcher_fires_on_esc_and_restores_terminal():
    master, slave = pty.openpty()
    try:
        before = _mode(slave)
        hits = []
        w = EscWatcher(lambda: hits.append(1), fd=slave)
        assert w.start() and w.active
        assert not termios.tcgetattr(slave)[3] & termios.ECHO
        os.write(master, b"\x1b[A")  # arrow key: ignored
        await asyncio.sleep(0.05)
        assert hits == []
        os.write(master, b"\x1b")
        await asyncio.sleep(0.05)
        assert hits == [1]
        with w.paused():
            assert not w.active and _mode(slave) == before
        assert w.active
        w.stop()
        assert _mode(slave) == before
    finally:
        os.close(master)
        os.close(slave)


def test_watcher_noop_when_not_a_tty(tmp_path):
    fd = os.open(tmp_path / "x", os.O_CREAT | os.O_WRONLY)
    try:
        assert EscWatcher(lambda: None, fd=fd).start() is False
    finally:
        os.close(fd)


class Slow(Provider):
    """Streams a few chunks, then hangs until cancelled."""

    async def stream(self, req: ChatRequest):
        yield TextDelta("正在思考")
        yield TextDelta("……")
        await asyncio.sleep(30)
        yield TextDelta("never")


async def test_abort_mid_stream_keeps_partial_reply(tmp_path):
    loop = AgentLoop(ModelRouter(primary=("f:m", Slow()), fallback=[]), ToolRegistry(), tmp_path)
    rc = RunContext(run_id="", session_id="s", workspace=tmp_path)
    abort = asyncio.Event()
    asyncio.get_running_loop().call_later(0.1, abort.set)
    started = time.monotonic()
    events = [e async for e in loop.run(rc, "hi", abort=abort)]
    assert time.monotonic() - started < 2
    assert events[-1].kind == "run_aborted"
    assert rc.history[-1]["role"] == "assistant"
    assert rc.history[-1]["content"].startswith("正在思考……") and "interrupted" in rc.history[-1]["content"]


async def test_abort_mid_tool_kills_command_and_closes_tool_calls(tmp_path):
    marker = tmp_path / "done.txt"
    reg = ToolRegistry()
    reg.register(shell.exec_tool)
    p = FakeProvider([[ToolCallFinished("c1", "exec", {"command": f"sleep 3 && touch {marker}"})]])
    loop = AgentLoop(ModelRouter(primary=("f:m", p), fallback=[]), reg, tmp_path)
    rc = RunContext(run_id="", session_id="s", workspace=tmp_path)
    abort = asyncio.Event()
    asyncio.get_running_loop().call_later(0.3, abort.set)
    started = time.monotonic()
    events = [e async for e in loop.run(rc, "run it", abort=abort)]
    assert time.monotonic() - started < 2
    kinds = [e.kind for e in events]
    assert kinds[-2:] == ["tool_finished", "run_aborted"]
    assert not events[-2].ok and "aborted" in events[-2].result_preview
    # transcript stays valid for the next turn: every tool_call has a tool result
    assert [m["role"] for m in rc.history] == ["user", "assistant", "tool"]
    await asyncio.sleep(3.2)
    assert not marker.exists()  # the shell process group was killed


async def test_next_turn_after_abort_works(tmp_path):
    p = FakeProvider([["好的，继续"]])
    loop = AgentLoop(ModelRouter(primary=("f:m", Slow()), fallback=[]), ToolRegistry(), tmp_path)
    rc = RunContext(run_id="", session_id="s", workspace=tmp_path)
    abort = asyncio.Event()
    asyncio.get_running_loop().call_later(0.05, abort.set)
    _ = [e async for e in loop.run(rc, "first", abort=abort)]
    loop.router = ModelRouter(primary=("f:m", p), fallback=[])
    events = [e async for e in loop.run(rc, "second")]
    assert events[-1].kind == "run_finished"
    assert [m["role"] for m in p.calls[0].messages[1:]] == ["user", "assistant", "user"]


def test_watcher_without_real_stdin(monkeypatch):
    import io
    import sys

    monkeypatch.setattr(sys, "stdin", io.StringIO(""))
    w = EscWatcher(lambda: None)
    assert w.fd == -1 and w.start() is False
