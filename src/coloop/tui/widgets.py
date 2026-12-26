"""Interactive widgets for the REPL: slash-command completion and an inline picker."""
from __future__ import annotations

from collections.abc import Callable, Iterable
from dataclasses import dataclass

from prompt_toolkit.application import Application
from prompt_toolkit.completion import CompleteEvent, Completer, Completion
from prompt_toolkit.document import Document
from prompt_toolkit.key_binding import KeyBindings
from prompt_toolkit.layout import HSplit, Layout, Window
from prompt_toolkit.layout.controls import FormattedTextControl
from prompt_toolkit.output import ColorDepth
from prompt_toolkit.styles import Style

LIGHT_BLUE = "#8ec5ff"
MUTED = "#7a8696"

# slash command -> short description shown in the completion menu
SLASH_COMMANDS: dict[str, str] = {
    "/model": "查看或切换模型",
    "/permissions": "查看或切换权限模式",
    "/resume": "恢复历史会话",
    "/compact": "压缩上下文（可附加要求）",
    "/usage": "本会话用量与上下文占用",
    "/memory": "查看长期记忆（forget <来源> 清理）",
    "/skills": "列出技能并重新扫描",
    "/new": "开始新会话",
    "/help": "显示帮助",
    "/exit": "退出",
}

ModelSource = Callable[[], list[tuple[str, str]]]  # -> [(model_id, meta)]


class SlashCompleter(Completer):
    """``/`` → command menu; ``/model <prefix>`` → model ids of the current provider."""

    def __init__(self, commands: dict[str, str], models: ModelSource, modes: dict[str, str] | None = None):
        self.commands = commands
        self.models = models
        self.modes = modes or {}

    def get_completions(self, document: Document, complete_event: CompleteEvent) -> Iterable[Completion]:
        text = document.text_before_cursor
        if not text.startswith("/"):
            return
        if " " not in text:
            for name, desc in self.commands.items():
                if name.startswith(text):
                    yield Completion(name, start_position=-len(text), display_meta=desc)
            return
        if text.startswith("/model "):
            arg = text[len("/model "):]
            if " " in arg:
                return
            for model_id, meta in self.models():
                if model_id.startswith(arg):
                    yield Completion(model_id, start_position=-len(arg), display_meta=meta)
        elif text.startswith("/permissions "):
            arg = text[len("/permissions "):]
            if " " in arg:
                return
            for mode, desc in self.modes.items():
                if mode.startswith(arg):
                    yield Completion(mode, start_position=-len(arg), display_meta=desc)


@dataclass(slots=True)
class PickerRow:
    label: str
    meta: str = ""


PICKER_STYLE = Style.from_dict(
    {
        "title": "bold",
        "selected": f"bold {LIGHT_BLUE}",
        "meta": MUTED,
        "hint": MUTED,
    }
)


def build_picker_app(
    title: str,
    rows: list[PickerRow],
    initial: int = 0,
    color_depth: ColorDepth | None = None,
) -> Application[int | None]:
    """Inline list picker: ↑↓/j/k move, 1–9 jump-select, Enter confirm, Esc/Ctrl+C cancel.

    Returns the selected index, or None when cancelled.
    """
    state = {"i": max(0, min(initial, len(rows) - 1)) if rows else 0}

    def render():
        out: list[tuple[str, str]] = [("class:title", f"{title}\n")]
        for i, row in enumerate(rows):
            selected = i == state["i"]
            style = "class:selected" if selected else ""
            out.append((style, f"{'❯' if selected else ' '} {i + 1}. {row.label}"))
            if row.meta:
                out.append(("class:meta", f"  {row.meta}"))
            out.append(("", "\n"))
        out.append(("class:hint", "↑↓ 选择 · Enter 确认 · Esc 取消"))
        return out

    kb = KeyBindings()

    def move(delta: int) -> None:
        if rows:
            state["i"] = (state["i"] + delta) % len(rows)

    @kb.add("up")
    @kb.add("k")
    def _(event) -> None:
        move(-1)

    @kb.add("down")
    @kb.add("j")
    @kb.add("tab")
    def _(event) -> None:
        move(1)

    @kb.add("enter")
    def _(event) -> None:
        event.app.exit(result=state["i"] if rows else None)

    @kb.add("escape", eager=True)
    @kb.add("c-c")
    @kb.add("q")
    def _(event) -> None:
        event.app.exit(result=None)

    for digit in range(1, 10):

        @kb.add(str(digit))
        def _(event, d=digit) -> None:
            if d <= len(rows):
                event.app.exit(result=d - 1)

    window = Window(
        FormattedTextControl(render, focusable=True, show_cursor=False),
        wrap_lines=False,  # long descriptions are clipped at the terminal edge
        dont_extend_height=True,
    )
    return Application(
        layout=Layout(HSplit([window])),
        key_bindings=kb,
        style=PICKER_STYLE,
        full_screen=False,
        erase_when_done=True,
        mouse_support=False,
        color_depth=color_depth,
    )
