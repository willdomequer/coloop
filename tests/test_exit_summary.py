"""Exit summary: usage metering, code-change counting, summary text, --resume flag."""
from __future__ import annotations

from pathlib import Path

from rich.console import Console
from typer.testing import CliRunner

from coloop import cli
from coloop.core.errors import RetryableError
from coloop.core.loop import AgentLoop, RunContext
from coloop.core.usage import UsageMeter
from coloop.llm.base import FakeProvider, TextDelta, ToolCallFinished, Usage
from coloop.llm.router import ModelRouter
from coloop.tools.builtin import files, register_all
from coloop.tools.registry import ToolRegistry
from coloop.tui.summary import build_exit_summary, fmt_duration


def _text(renderable) -> str:
    c = Console(record=True, width=200, color_system=None)
    c.print(renderable, end="")
    return c.export_text()


def test_fmt_duration():
    assert fmt_duration(0) == "0.0s"
    assert fmt_duration(13.5) == "13.5s"
    assert fmt_duration(65.2) == "1m 5.2s"
    assert fmt_duration(3725) == "1h 2m 5s"


def test_count_line_changes():
    assert files.count_line_changes("", "a\nb\nc") == (3, 0)
    assert files.count_line_changes("a\nb\nc", "a\nB\nc\nd") == (2, 1)
    assert files.count_line_changes("same", "same") == (0, 0)


def test_summary_empty_matches_codebuddy_shape():
    out = _text(build_exit_summary(UsageMeter(), 13.5, None, False))
    assert out.splitlines() == [
        "Total duration (API):  0.0s",
        "Total duration (wall): 13.5s",
        "Total code changes:    0 lines added, 0 lines removed",
        "Usage by model:        0 input, 0 output, 0 cache read, 0 cache write",
    ]


def test_summary_with_models_and_resume_hints(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    m = UsageMeter(api_seconds=4.25, lines_added=12, lines_removed=3)
    m.add_usage("hunyuan:hy4", Usage(25771, 2125, 100, 0))
    m.add_usage("anthropic:claude-sonnet-4-5", Usage(10, 5, 0, 7))
    m.by_model["hunyuan:hy4"].requests = m.by_model["anthropic:claude-sonnet-4-5"].requests = 1
    out = _text(build_exit_summary(m, 75, "abc123", True, tmp_path))
    assert "Total duration (API):  4.2s" in out and "Total duration (wall): 1m 15.0s" in out
    assert "12 lines added, 3 lines removed" in out
    assert "hunyuan:hy4:                  25,771 input, 2,125 output, 100 cache read, 0 cache write" in out
    assert "anthropic:claude-sonnet-4-5:  10 input, 5 output, 0 cache read, 7 cache write" in out
    assert "To resume this session: coloop chat --resume=abc123\n" in out
    assert "or resume last session: coloop chat -c" in out


def test_summary_adds_workspace_flag_when_not_cwd(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    other = tmp_path / "proj"
    other.mkdir()
    out = _text(build_exit_summary(UsageMeter(), 1, "abc", True, other))
    assert f"--resume=abc -w {other}" in out and f"coloop chat -c -w {other}" in out
    assert "To resume last session" not in out


def test_summary_only_continue_hint_when_current_not_saved():
    out = _text(build_exit_summary(UsageMeter(), 1, None, True))
    assert "To resume this session" not in out and "To resume last session: coloop chat -c" in out


async def test_loop_meters_tokens_api_time_and_code_changes(tmp_path):
    reg = ToolRegistry()
    register_all(reg)
    (tmp_path / "a.py").write_text("x = 1\ny = 2\n")
    p = FakeProvider([
        [ToolCallFinished("c1", "edit_file", {"path": "a.py", "old": "y = 2", "new": "y = 3\nz = 4"}),
         Usage(100, 10, 40, 0)],
        [ToolCallFinished("c2", "write_file", {"path": "b.py", "content": "print(1)\nprint(2)\n"}), Usage(120, 8)],
        [TextDelta("done"), Usage(130, 2)],
    ])
    loop = AgentLoop(ModelRouter(primary=("hunyuan:hy4", p), fallback=[]), reg, tmp_path)
    rc = RunContext(run_id="", session_id="s", workspace=tmp_path)
    _ = [e async for e in loop.run(rc, "edit")]
    m = loop.meter
    u = m.by_model["hunyuan:hy4"]
    assert (u.input_tokens, u.output_tokens, u.cache_read_tokens, u.requests) == (350, 20, 40, 3)
    assert (m.lines_added, m.lines_removed) == (4, 1)
    assert m.api_seconds > 0


async def test_meter_attributes_tokens_to_fallback_that_served():
    class Down:
        async def stream(self, req):
            raise RetryableError("503")
            yield

    backup = FakeProvider([[TextDelta("ok"), Usage(7, 3)]])
    router = ModelRouter(primary=("a:main", Down()), fallback=[("b:backup", backup)], max_retries=0, backoff_base=0)
    loop = AgentLoop(router, ToolRegistry(), Path("."))
    _ = [e async for e in loop.run(RunContext(run_id="", session_id="s"), "hi")]
    assert loop.meter.by_model["b:backup"].input_tokens == 7
    assert "a:main" not in loop.meter.by_model


async def test_repl_prints_summary_on_exit(tmp_path, monkeypatch):
    from coloop.sessions.repo import SessionStore
    from coloop.tui.repl import Repl

    monkeypatch.chdir(tmp_path)
    store = SessionStore.open(tmp_path / "s.db")
    loop = AgentLoop(ModelRouter(primary=("hunyuan:hy4", FakeProvider([[TextDelta("hi"), Usage(9, 1)]])),
                                 fallback=[]), ToolRegistry(), tmp_path, store=store)
    r = Repl(loop, tmp_path, "hunyuan:hy4")
    r.console = Console(record=True, width=160, color_system=None)
    r.interactive = False
    inputs = iter(["你好", "/exit"])

    async def fake_read():
        return next(inputs)

    r._read_input = fake_read
    await r.run()
    out = r.console.export_text()
    assert "Total duration (wall):" in out and "hunyuan:hy4:  9 input, 1 output" in out
    assert f"coloop chat --resume={r._rc.session_id}" in out and "or resume last session: coloop chat -c" in out


def test_chat_accepts_resume_equals(monkeypatch, tmp_path):
    seen = {}

    async def fake_run_repl(loop, ws, spec, provider_factory=None, resume_id=None):
        seen["resume_id"] = resume_id

    import coloop.tui.repl as repl_mod

    monkeypatch.setattr(repl_mod, "run_repl", fake_run_repl)
    monkeypatch.setattr(cli, "_make_provider", lambda spec: FakeProvider([]))
    store = cli._open_store(cli._load_config())
    store.ensure_session("deadbeef1234", workspace=tmp_path.resolve())
    store.append("deadbeef1234", {"role": "user", "content": "x"})
    store.close()
    res = CliRunner().invoke(cli.app, ["chat", "-w", str(tmp_path), "--resume=deadbeef"])
    assert res.exit_code == 0, res.output
    assert seen["resume_id"] == "deadbeef1234"
