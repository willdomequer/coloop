"""REPL input frame: layout structure and keyboard behaviour (via pipe input)."""
from prompt_toolkit.application import create_app_session
from prompt_toolkit.history import InMemoryHistory
from prompt_toolkit.input import create_pipe_input
from prompt_toolkit.layout import HSplit, Window
from prompt_toolkit.output import DummyOutput

from coloop.tui.repl import RULE_CHAR, build_input_app, hint_text


def test_hint_text():
    h = hint_text("hy4")
    assert "hy4" in h and "/help" in h and "Ctrl+D" in h


def test_layout_is_rule_input_rule_then_menu_or_hint():
    app = build_input_app(InMemoryHistory(), "hy4")
    root = app.layout.container
    assert isinstance(root, HSplit)
    top, _input, bottom, _menu, _hint = root.children
    for w in (top, bottom):
        assert isinstance(w, Window) and w.char == RULE_CHAR
    assert app.full_screen is False


async def test_enter_submits_text_and_records_history():
    hist = InMemoryHistory()
    with create_pipe_input() as inp, create_app_session(input=inp, output=DummyOutput()):
        inp.send_text("你好\r")
        result = await build_input_app(hist, "hy4").run_async()
    assert result == "你好"
    assert list(hist.get_strings()) == ["你好"]


async def _ctrl_d_session(*steps, window=None, monkeypatch=None):
    """steps: str keys to send, or float seconds to wait. Returns (result|'EOF'|'running', hint text)."""
    import asyncio

    import coloop.tui.repl as repl_mod

    if window is not None:
        monkeypatch.setattr(repl_mod, "EXIT_CONFIRM_SECONDS", window)
    with create_pipe_input() as inp, create_app_session(input=inp, output=DummyOutput()):
        app = build_input_app(InMemoryHistory(), "hy4")
        task = asyncio.create_task(app.run_async())
        await asyncio.sleep(0.05)
        for step in steps:
            if isinstance(step, str):
                inp.send_text(step)
                await asyncio.sleep(0.05)
            else:
                await asyncio.sleep(step)
        hint = "".join(t for _, t in app.layout.container.children[-1].content.content.text())
        try:
            return await asyncio.wait_for(asyncio.shield(task), 0.3), hint
        except EOFError:
            return "EOF", hint
        except TimeoutError:
            app.exit(result="")
            await task
            return "running", hint


async def test_single_ctrl_d_shows_hint_and_does_not_exit(monkeypatch):
    from coloop.tui.repl import EXIT_HINT

    result, hint = await _ctrl_d_session("\x04", monkeypatch=monkeypatch)
    assert result == "running" and hint == EXIT_HINT == "Press ctrl + D again to exit"


async def test_double_ctrl_d_exits():
    result, _ = await _ctrl_d_session("\x04", "\x04")
    assert result == "EOF"


async def test_ctrl_d_window_expires(monkeypatch):
    result, hint = await _ctrl_d_session("\x04", 0.3, "\x04", window=0.2, monkeypatch=monkeypatch)
    assert result == "running"  # the second press re-armed instead of exiting
    assert hint == "Press ctrl + D again to exit"
    result, hint = await _ctrl_d_session("\x04", 0.3, window=0.2, monkeypatch=monkeypatch)
    assert result == "running" and "Ctrl+D 退出" in hint  # normal hint restored


async def test_typing_cancels_pending_exit():
    # Ctrl+D, type "a", erase it, Ctrl+D → only armed again, not exited
    result, hint = await _ctrl_d_session("\x04", "a", "\x7f", "\x04")
    assert result == "running" and hint == "Press ctrl + D again to exit"


# ---------------------------------------------------------------- banner
def _render(renderable, width):
    from rich.console import Console

    c = Console(width=width, record=True, color_system=None)
    c.print(renderable)
    return c.export_text()


def test_banner_wide_has_logo_info_and_recent(tmp_path):
    from coloop.tui.banner import build_banner

    out = _render(build_banner("0.1.0", "hy4", tmp_path, ["启动下 coloop", "/new"], 110, 40), 110)
    assert "Coloop v0.1.0" in out
    assert "██████████" in out
    assert "Tips for getting started" in out and "Recent activity" in out
    assert "启动下 coloop" in out and "/new" in out
    assert "hy4 · max 40 turns" in out and tmp_path.name in out  # tail of a long path survives
    assert all(len(line) <= 110 for line in out.splitlines())


def test_banner_narrow_drops_logo(tmp_path):
    from coloop.tui.banner import build_banner

    out = _render(build_banner("0.1.0", "hy4", tmp_path, [], 60), 60)
    assert "██" not in out
    assert "暂无记录" in out


def test_recent_activity_dedup_newest_first(tmp_path):
    from prompt_toolkit.history import FileHistory

    from coloop.tui.banner import recent_activity

    p = tmp_path / "history"
    h = FileHistory(str(p))
    for s in ["a", "b", "a", "c\nd", "e"]:
        h.append_string(s)
    assert recent_activity(p, limit=3) == ["e", "c d", "a"]
    assert recent_activity(tmp_path / "missing") == []


def test_short_path():
    from pathlib import Path

    from coloop.tui.banner import short_path

    assert short_path(Path.home() / "proj", 50) == "~/proj"
    assert short_path(Path("/a/b/c/very-long-leaf"), 12) == "…y-long-leaf"
    assert len(short_path(Path("/x" * 40), 20)) == 20


# ---------------------------------------------------------------- slash menu / picker
from prompt_toolkit.completion import CompleteEvent
from prompt_toolkit.document import Document

from coloop.tui.widgets import SLASH_COMMANDS, PickerRow, SlashCompleter, build_picker_app


def _complete(text):
    c = SlashCompleter(SLASH_COMMANDS, lambda: [("hy4", "当前"), ("hy4-flash", "1M ctx")])
    return [(x.text, x.display_meta_text) for x in c.get_completions(Document(text), CompleteEvent())]


def test_slash_lists_all_commands_with_descriptions():
    out = _complete("/")
    assert [t for t, _ in out] == [
        "/model", "/permissions", "/resume", "/compact", "/usage", "/memory", "/skills", "/new", "/help", "/exit"]
    assert dict(out)["/model"] == "查看或切换模型"


def test_slash_prefix_filters_and_plain_text_has_no_menu():
    assert [t for t, _ in _complete("/mo")] == ["/model"]
    assert _complete("你好") == []
    assert _complete("/tmp/x") == []


def test_model_argument_completion():
    assert [t for t, _ in _complete("/model ")] == ["hy4", "hy4-flash"]
    assert [t for t, _ in _complete("/model hy4-f")] == ["hy4-flash"]
    assert _complete("/model hy4 --default x") == []


async def _run_input(*chunks, completer=True):
    """Send key chunks with short pauses (like a human typing) so async completion can run."""
    import asyncio

    hist = InMemoryHistory()
    comp = SlashCompleter(SLASH_COMMANDS, lambda: [("hy4", ""), ("hy4-flash", "")]) if completer else None
    with create_pipe_input() as inp, create_app_session(input=inp, output=DummyOutput()):
        task = asyncio.create_task(build_input_app(hist, "hy4", comp).run_async())
        for chunk in chunks:
            await asyncio.sleep(0.05)
            inp.send_text(chunk)
        return await asyncio.wait_for(task, 3)


async def test_enter_on_prefix_takes_first_command():
    assert await _run_input("/mo\r") == "/model"


async def test_enter_on_exact_command_runs_it():
    assert await _run_input("/model\r") == "/model"
    assert await _run_input("/model \r") == "/model "


async def test_enter_on_model_prefix_completes_model():
    assert await _run_input("/model hy4-f\r") == "/model hy4-flash"


async def test_arrow_down_selects_menu_item():
    # "/" opens the menu; ↓ highlights the first item (/model), ↓ again → /permissions
    assert await _run_input("/", "\x1b[B", "\x1b[B", "\r") == "/permissions"


async def test_fast_enter_before_menu_still_resolves_prefix():
    assert await _run_input("/mo\r") == "/model"     # all keys in one burst


async def _pick(keys, rows=3, initial=0):
    with create_pipe_input() as inp, create_app_session(input=inp, output=DummyOutput()):
        inp.send_text(keys)
        return await build_picker_app("选择模型", [PickerRow(f"m{i}") for i in range(rows)], initial).run_async()


async def test_picker_keys():
    assert await _pick("\r", initial=1) == 1
    assert await _pick("\x1b[B\r") == 1          # down
    assert await _pick("\x1b[A\r") == 2          # up wraps to last
    assert await _pick("jj\r") == 2
    assert await _pick("3") == 2                  # digit jump-select
    assert await _pick("9\r") == 0               # out-of-range digit ignored
    assert await _pick("q") is None
    assert await _pick("\x03") is None           # Ctrl+C


def test_unknown_command_detection():
    from coloop.tui.repl import _looks_like_command

    assert _looks_like_command("/foo")
    assert _looks_like_command("/model-x arg")
    assert not _looks_like_command("/tmp/a.txt 是什么")
    assert not _looks_like_command("你好 /model")


def test_slash_menu_colors_white_and_sky_blue_selected():
    from coloop.tui.repl import MENU_SELECTED, MENU_TEXT, PROMPT_STYLE

    def fg(classes):
        return PROMPT_STYLE.get_attrs_for_style_str(classes).color

    assert MENU_TEXT == "#ffffff" and MENU_SELECTED == "#87ceeb"
    assert fg("class:completion-menu,completion-menu.completion") == "ffffff"
    assert fg("class:completion-menu,completion-menu.completion,completion-menu.completion.current") == "87ceeb"
    # descriptions stay grey, selected or not — only the command is highlighted
    assert fg("class:completion-menu,completion-menu.meta.completion,completion-menu.meta.completion.current") == "7a8696"
