"""Interactive REPL for `coloop chat` (M0: single-session, in-process).

The input area is an inline prompt_toolkit layout framed by two rules
(CodeBuddy CLI style), rendered right where the cursor is:

    ──────────────────────────────
    › your message
    ──────────────────────────────
      hy4 · /help 帮助 · /new 新会话 · Ctrl+D 退出
"""
from __future__ import annotations

import asyncio
import contextlib
import os
import re
import sys
from collections.abc import Callable
from pathlib import Path

from prompt_toolkit.application import Application
from prompt_toolkit.buffer import Buffer
from prompt_toolkit.completion import CompleteEvent, Completer
from prompt_toolkit.filters import Condition, completion_is_selected, has_completions
from prompt_toolkit.history import FileHistory, History
from prompt_toolkit.key_binding import KeyBindings, merge_key_bindings
from prompt_toolkit.key_binding.defaults import load_key_bindings
from prompt_toolkit.layout import ConditionalContainer, HSplit, Layout, Window
from prompt_toolkit.layout.controls import BufferControl, FormattedTextControl
from prompt_toolkit.layout.dimension import Dimension
from prompt_toolkit.layout.menus import CompletionsMenuControl
from prompt_toolkit.layout.processors import BeforeInput
from prompt_toolkit.output import ColorDepth
from prompt_toolkit.styles import Style
from rich.console import Console
from rich.markup import escape
from rich.text import Text

from coloop import __version__
from coloop.config import load_config, save_config
from coloop.core.events import MessageDelta, RunFinished, ToolFinished, ToolStarted
from coloop.core.loop import AgentLoop, RunContext
from coloop.llm.base import Provider
from coloop.llm.providers import (
    ModelInfo,
    ProviderConfigError,
    known_models,
    list_models,
    make_provider,
    provider_name,
    resolve_spec,
)
from coloop.llm.router import ModelRouter
from coloop.paths import coloop_home
from coloop.tui.banner import print_banner
from coloop.tui.widgets import SLASH_COMMANDS, PickerRow, SlashCompleter, build_picker_app

SLASH_HELP = """输入 / 弹出命令菜单（↑↓ 选择，Tab/Enter 补全）

/model                     打开模型选择器（↑↓ 选择，Enter 确认，Esc 取消）
/model <编号|名称>          切换模型（同一 provider，如 /model hy4-flash 或 /model 2）
/model <provider:model>    切换到其他 provider（如 /model openai:gpt-4o）
/model <...> --default     切换并写入 ~/.coloop/coloop.toml 作为默认模型
/new                       开始新会话
/help                      显示帮助
/exit                      退出
"""

MODEL_LIST_TIMEOUT = 8.0

RULE_CHAR = "─"
LIGHT_BLUE = "#8ec5ff"
MENU_TEXT = "#ffffff"       # slash-command menu: unselected commands
MENU_SELECTED = "#87ceeb"   # slash-command menu: selected command (sky blue)
PROMPT_STYLE = Style.from_dict(
    {
        "rule": LIGHT_BLUE,
        "prompt": f"bold {LIGHT_BLUE}",
        "hint": "#7a8696",
        "completion-menu": "noinherit",
        "completion-menu.completion": f"noinherit {MENU_TEXT}",
        "completion-menu.completion.current": f"noinherit bold {MENU_SELECTED}",
        "completion-menu.meta.completion": "noinherit #7a8696",
        "completion-menu.meta.completion.current": "noinherit #7a8696",
        "scrollbar.background": "noinherit",
        "scrollbar.button": "noinherit",
    }
)
MENU_MAX_HEIGHT = 8


def hint_text(model: str) -> str:
    return f"  {model} · /model 切换模型 · /help 帮助 · /new 新会话 · Ctrl+D 退出"


def build_input_app(history: History, model: str, completer: Completer | None = None) -> Application[str]:
    """Inline (non-fullscreen) input box: rule / `› input` / rule / (completion menu | hint).

    Typing ``/`` opens the slash-command menu right below the box (CodeBuddy CLI style).
    """
    buffer = Buffer(
        history=history,
        multiline=False,
        completer=completer,
        complete_while_typing=True,
        accept_handler=lambda b: _accept(b),
    )

    def _accept(buf: Buffer) -> bool:
        app.exit(result=buf.text)
        return False

    kb = KeyBindings()
    is_empty = Condition(lambda: buffer.text == "")

    @kb.add("c-c")
    def _(event) -> None:
        event.app.exit(exception=KeyboardInterrupt())

    @kb.add("c-d", filter=is_empty)
    def _(event) -> None:
        event.app.exit(exception=EOFError())

    is_slash = Condition(lambda: buffer.text.startswith("/"))

    @kb.add("enter", filter=is_slash & ~completion_is_selected)
    def _(event) -> None:
        """Slash input with nothing highlighted: an exact command runs as typed, a prefix takes
        the first match. Completions are computed here synchronously, so a fast Enter that beats
        the async menu still resolves ``/mo`` → ``/model``."""
        buf = event.current_buffer
        if completer is not None and buf.text.strip() not in SLASH_COMMANDS:
            first = next(iter(completer.get_completions(buf.document, CompleteEvent())), None)
            if first is not None:
                buf.apply_completion(first)
        buf.validate_and_handle()

    def rule() -> Window:
        return Window(height=1, char=RULE_CHAR, style="class:rule")

    layout = HSplit(
        [
            rule(),
            Window(
                BufferControl(buffer, input_processors=[BeforeInput("› ", style="class:prompt")]),
                wrap_lines=True,
                dont_extend_height=True,
            ),
            rule(),
            ConditionalContainer(
                Window(CompletionsMenuControl(), height=Dimension(max=MENU_MAX_HEIGHT), dont_extend_height=True),
                filter=has_completions,
            ),
            ConditionalContainer(
                Window(FormattedTextControl([("class:hint", hint_text(model))]), height=1),
                filter=~has_completions,
            ),
        ]
    )
    app: Application[str] = Application(
        layout=Layout(layout, focused_element=buffer),
        key_bindings=merge_key_bindings([load_key_bindings(), kb]),
        style=PROMPT_STYLE,
        full_screen=False,
        erase_when_done=True,  # the box disappears after submit; the message is echoed instead
        mouse_support=False,
        color_depth=_color_depth(),
    )
    return app


def _color_depth() -> ColorDepth | None:
    """Use exact 24-bit colours when the terminal advertises truecolor; else prompt_toolkit's default."""
    if os.environ.get("COLORTERM", "").lower() in ("truecolor", "24bit"):
        return ColorDepth.DEPTH_24_BIT
    return None


ProviderFactory = Callable[[str], Provider]


class Repl:
    def __init__(
        self,
        loop: AgentLoop,
        workspace: Path,
        model: str,
        agent_id: str = "main",
        provider_factory: ProviderFactory | None = None,
        model_lister: Callable[[str], object] | None = None,
    ):
        self.loop = loop
        self.provider_factory = provider_factory or make_provider
        self.model_lister = model_lister or (lambda spec: list_models(spec, timeout=MODEL_LIST_TIMEOUT))
        self._model_choices: list[str] = []
        self._model_cache: dict[str, list[ModelInfo]] = {}  # provider -> models (for completion)
        self.interactive = sys.stdin.isatty() and sys.stdout.isatty()
        self._completer = SlashCompleter(SLASH_COMMANDS, self._model_completions)
        self.workspace = workspace.resolve()
        self.model = model
        self.agent_id = agent_id
        self.console = Console()
        self.history: list[dict] = []
        self.session_counter = 0
        self._history_path = coloop_home() / "history"
        self._history_path.parent.mkdir(parents=True, exist_ok=True)
        self._input_history = FileHistory(str(self._history_path))

    def _new_session(self) -> RunContext:
        self.history = []
        self.session_counter += 1
        return RunContext(
            run_id="",
            session_id=f"local-{self.session_counter}",
            agent_id=self.agent_id,
            workspace=self.workspace,
            history=self.history,
        )

    def _model_label(self) -> str:
        return self.model.split(":", 1)[1] if ":" in self.model else self.model

    async def _read_input(self) -> str:
        return await build_input_app(self._input_history, self._model_label(), self._completer).run_async()

    def _model_completions(self) -> list[tuple[str, str]]:
        provider = provider_name(self.model)
        models = self._model_cache.get(provider) or known_models(self.model)
        out = []
        for m in models:
            meta = "当前" if f"{provider}:{m.id}" == self.model else (_fmt_ctx(m.context_length) if m.context_length else "")
            out.append((m.id, meta))
        return out

    async def _prefetch_models(self) -> None:
        """Warm the completion cache in the background; failures are silent."""
        with contextlib.suppress(Exception):
            models = await asyncio.wait_for(self.model_lister(self.model), timeout=MODEL_LIST_TIMEOUT + 2)
            if models:
                self._model_cache[provider_name(self.model)] = list(models)

    # ------------------------------------------------------------------ /model
    async def _fetch_models(self, spec: str) -> list[ModelInfo] | None:
        """Model list of ``spec``'s provider, or None when it cannot be fetched."""
        try:
            with self.console.status("[dim]正在获取模型列表…[/dim]", spinner="dots"):
                models = await asyncio.wait_for(self.model_lister(spec), timeout=MODEL_LIST_TIMEOUT + 2)
            if models:
                self._model_cache[provider_name(spec)] = list(models)
            return models
        except Exception as exc:  # noqa: BLE001 - listing is best-effort; never break the REPL
            reason = "超时" if isinstance(exc, TimeoutError) else str(exc)[:160]
            self.console.print(f"[yellow]无法获取 {escape(provider_name(spec))} 的模型列表：{escape(reason)}[/yellow]")
            return None

    async def _show_models(self) -> None:
        current = self.model
        provider = provider_name(current)
        if not self.interactive:  # the picker already marks the current model
            self.console.print(f"当前模型：[bold {LIGHT_BLUE}]{escape(current)}[/]")
        models = await self._fetch_models(current)
        if models is None:  # endpoint unreachable: fall back to the built-in catalogue
            models = known_models(current)
        choices = [f"{provider}:{m.id}" for m in models]
        for spec in self.loop.config.model.fallback:  # configured fallbacks are selectable too
            if spec not in choices:
                choices.append(spec)
        if current not in choices:
            choices.insert(0, current)
        self._model_choices = choices
        info = {f"{provider}:{m.id}": m for m in models}
        if self.interactive:
            await self._pick_model(choices, info, current)
            return
        self.console.print()
        for i, spec in enumerate(choices, 1):
            m = info.get(spec)
            extra = []
            if m and m.context_length:
                extra.append(_fmt_ctx(m.context_length))
            if spec in self.loop.config.model.fallback:
                extra.append("fallback")
            row = Text(no_wrap=True, overflow="ellipsis")
            row.append(" ")
            row.append("●" if spec == current else " ", style=f"bold {LIGHT_BLUE}")
            row.append(f" {i}. {spec}")
            if extra:
                row.append(f" ({', '.join(extra)})", style="dim")
            if m and m.description:
                row.append(f"  {m.description}", style="dim")
            row.truncate(self.console.width, overflow="ellipsis")  # by display width, CJK-safe
            self.console.print(row)
        self.console.print()
        self.console.print("[dim]用 /model <编号|名称|provider:model> 切换，加 --default 保存为默认[/dim]")
        self.console.print()

    async def _pick_model(self, choices: list[str], info: dict[str, ModelInfo], current: str) -> None:
        rows = []
        for spec in choices:
            m = info.get(spec)
            tags = []
            if spec == current:
                tags.append("当前")
            if m and m.context_length:
                tags.append(_fmt_ctx(m.context_length))
            if spec in self.loop.config.model.fallback:
                tags.append("fallback")
            meta = " · ".join(tags)
            if m and m.description:
                meta = f"{meta}  {m.description}" if meta else m.description
            rows.append(PickerRow(spec, meta))
        idx = await build_picker_app(
            "选择模型", rows, initial=choices.index(current), color_depth=_color_depth()
        ).run_async()
        if idx is None:
            self.console.print("[dim]已取消，保持当前模型[/dim]\n")
            return
        if choices[idx] == current:
            self.console.print(f"[dim]仍使用 {escape(current)}[/dim]\n")
            return
        await self._switch_and_report(choices[idx], save=False, validate=False)

    async def _cmd_model(self, arg: str) -> None:
        parts = arg.split()
        save = any(p in ("--default", "-d") for p in parts)
        parts = [p for p in parts if p not in ("--default", "-d")]
        if not parts:
            await self._show_models()
            return
        target = parts[0]
        if target.isdigit():
            idx = int(target)
            if not self._model_choices:
                self.console.print("[yellow]先运行 /model 查看列表，再按编号切换[/yellow]\n")
                return
            if not 1 <= idx <= len(self._model_choices):
                self.console.print(f"[red]编号超出范围：1–{len(self._model_choices)}[/red]\n")
                return
            spec = self._model_choices[idx - 1]
        else:
            spec = resolve_spec(target, self.model)
        await self._switch_and_report(spec, save=save, validate=True)

    async def _switch_and_report(self, spec: str, save: bool, validate: bool) -> None:
        models = await self._fetch_models(spec) if validate else None
        if models is not None:
            ids = {m.id for m in models}
            model_id = spec.split(":", 1)[1]
            if ids and model_id not in ids:
                avail = ", ".join(sorted(ids))
                self.console.print(f"[red]{escape(provider_name(spec))} 没有模型 {escape(model_id)}，可选：{escape(avail)}[/red]\n")
                return
        try:
            self.switch_model(spec)
        except ProviderConfigError as exc:
            self.console.print(f"[red]无法切换到 {escape(spec)}：{escape(str(exc))}[/red]\n")
            return
        self.console.print(f"已切换到 [bold {LIGHT_BLUE}]{escape(spec)}[/]（当前会话上下文保留）")
        if save:
            cfg = load_config()
            cfg.model.primary = spec
            path = save_config(cfg)
            self.console.print(f"[dim]已保存为默认模型：{escape(str(path))}[/dim]")
        self.console.print()

    def switch_model(self, spec: str) -> None:
        """Swap the primary model in place; fallbacks and conversation history are kept."""
        provider = self.provider_factory(spec)
        old = self.loop.router
        self.loop.router = ModelRouter(
            primary=(spec, provider),
            fallback=[f for f in old.fallback if f[0] != spec],
            max_retries=old.max_retries,
            backoff_base=old.backoff_base,
        )
        self.loop.config.model.primary = spec
        self.model = spec

    def _echo_user(self, text: str) -> None:
        self.console.print(f"[bold {LIGHT_BLUE}]›[/] {escape(text)}")
        self.console.print()

    async def _run_one(self, rc: RunContext, text: str, abort: asyncio.Event) -> None:
        printed_text = False
        async for ev in self.loop.run(rc, text, abort=abort):
            if isinstance(ev, MessageDelta):
                self.console.print(ev.text, end="", markup=False, highlight=False, soft_wrap=True)
                printed_text = True
            elif isinstance(ev, ToolStarted):
                if printed_text:
                    self.console.print()
                    printed_text = False
                self.console.print(f"[dim]⏺ {escape(ev.name)}  {escape(ev.args_summary[:120])}[/dim]")
            elif isinstance(ev, ToolFinished):
                status = "ok" if ev.ok else "failed"
                preview = escape(ev.result_preview.replace("\n", " ")[:120])
                color = "dim" if ev.ok else "red"
                self.console.print(f"[{color}]  ↳ {status} ({ev.duration_ms}ms) {preview}[/{color}]")
            elif isinstance(ev, RunFinished):
                if not printed_text and ev.text:
                    self.console.print(ev.text, markup=False, highlight=False)
                self.console.print()
                u = ev.usage
                self.console.print(
                    f"[dim]  [{u.get('turns', 0)} turns · in {u.get('input_tokens', 0)} · "
                    f"out {u.get('output_tokens', 0)}][/dim]"
                )
                self.console.print()
            elif ev.kind in ("run_failed", "run_aborted"):
                if printed_text:
                    self.console.print()
                detail = escape(str(getattr(ev, "error", getattr(ev, "reason", ""))))
                self.console.print(f"[red]{ev.kind}: {detail}[/red]")
                self.console.print()

    async def run(self) -> None:
        self._rc = self._new_session()
        print_banner(
            self.console,
            version=__version__,
            model=self._model_label(),
            workspace=self.workspace,
            history_path=self._history_path,
            max_turns=self.loop.config.agent.max_turns,
        )
        prefetch = asyncio.create_task(self._prefetch_models())
        try:
            await self._loop_forever()
        finally:
            prefetch.cancel()

    async def _loop_forever(self) -> None:
        rc = self._rc
        while True:
            try:
                text = await self._read_input()
            except (EOFError, KeyboardInterrupt):
                return
            text = text.strip()
            if not text:
                continue
            self._echo_user(text)
            if text in ("/exit", "/quit"):
                return
            if text == "/help":
                self.console.print(SLASH_HELP, markup=False)
                continue
            if text == "/model" or text.startswith("/model "):
                await self._cmd_model(text[len("/model"):])
                continue
            if text in ("/new", "/reset"):
                rc = self._rc = self._new_session()
                self.console.print("[dim]new session[/dim]")
                self.console.print()
                continue
            if _looks_like_command(text):
                self.console.print(f"[yellow]未知命令 {escape(text.split()[0])}[/yellow]，输入 [bold]/[/bold] 查看可用命令\n")
                continue
            abort = asyncio.Event()
            try:
                await self._run_one(rc, text, abort)
            except asyncio.CancelledError:
                self.console.print("\n[dim]interrupted[/dim]")


_COMMAND_RE = re.compile(r"^/[A-Za-z][\w-]*$")


def _looks_like_command(text: str) -> bool:
    """``/foo`` or ``/foo args`` — but not a path such as ``/tmp/x 是什么``."""
    return bool(_COMMAND_RE.match(text.split()[0]))


def _fmt_ctx(tokens: int) -> str:
    if tokens >= 1_000_000:
        return f"{tokens / 1_048_576:.0f}M ctx" if tokens % 1_048_576 == 0 else f"{tokens / 1_000_000:.1f}M ctx"
    return f"{tokens // 1000}K ctx"


async def run_repl(
    loop: AgentLoop, workspace: Path, model: str, provider_factory: ProviderFactory | None = None
) -> None:
    await Repl(loop, workspace, model, provider_factory=provider_factory).run()
