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
import signal
import sys
import time
import uuid
from collections.abc import Callable
from datetime import datetime
from pathlib import Path

from prompt_toolkit import PromptSession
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
from rich.cells import cell_len
from rich.console import Console
from rich.markup import escape
from rich.text import Text

from coloop import __version__
from coloop.config import load_config, save_config
from coloop.core.events import (
    ContextCompacted,
    MessageDelta,
    RunFinished,
    SubagentEvent,
    ToolFinished,
    ToolStarted,
)
from coloop.core.loop import AgentLoop, RunContext, restore_session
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
from coloop.security.policy import PERMISSION_MODES, normalize_mode
from coloop.tools.approval import ALLOW_ONCE, ALLOW_SESSION, DENY, ApprovalRequest
from coloop.tools.builtin.agent import render_todos
from coloop.tui.banner import print_banner
from coloop.tui.keys import EscWatcher
from coloop.tui.summary import build_exit_summary
from coloop.tui.widgets import SLASH_COMMANDS, PickerRow, SlashCompleter, build_picker_app

SLASH_HELP = """输入 / 弹出命令菜单（↑↓ 选择，Tab/Enter 补全）

/model                     打开模型选择器（↑↓ 选择，Enter 确认，Esc 取消）
/model <编号|名称>          切换模型（同一 provider，如 /model hy4-flash 或 /model 2）
/model <provider:model>    切换到其他 provider（如 /model openai:gpt-4o）
/model <...> --default     切换并写入 ~/.coloop/coloop.toml 作为默认模型
/permissions [模式]         查看/切换权限模式：read_only · ask · auto · full（加 --default 保存）
/resume [会话ID前缀]        恢复历史会话（不带参数打开选择器）
/compact [要求]             把较早的对话压缩成摘要，释放上下文（原始记录仍保存）
/usage                     本会话 token 用量、上下文占用、压缩次数
/memory                    查看长期记忆（USER.md / MEMORY.md / 每日笔记）及来源统计
/memory forget <来源>       删除某一来源的全部记忆：untrusted · agent · owner
/skills                    重新扫描并列出技能（新增技能从下一条消息起可用）
/new                       开始新会话
/help                      显示帮助
/exit                      退出

运行中按 Esc（或 Ctrl+C）中断当前任务，包括正在执行的命令；危险命令会弹出确认（允许本次 / 本会话允许同类 / 拒绝）。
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
        "exit-hint": "#c0c6cf",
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
EXIT_CONFIRM_SECONDS = 1.0  # a second Ctrl+D within this window exits
EXIT_HINT = "Press ctrl + D again to exit"


def hint_text(model: str, mode: str | None = None) -> str:
    label = f"{model} · {mode}" if mode else model
    return f"  {label} · /model 切换模型 · /help 帮助 · /new 新会话 · 运行中 Esc 中断 · 连按 Ctrl+D 退出"


def build_input_app(
    history: History, model: str, completer: Completer | None = None, mode: str | None = None
) -> Application[str]:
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
    exit_armed = {"until": 0.0}  # monotonic deadline for the confirming Ctrl+D

    def _disarm(_buf: Buffer) -> None:
        exit_armed["until"] = 0.0

    buffer.on_text_changed += _disarm  # typing anything cancels the pending exit

    def hint_fragments() -> list[tuple[str, str]]:
        if time.monotonic() < exit_armed["until"]:
            return [("class:exit-hint", EXIT_HINT)]
        return [("class:hint", hint_text(model, mode))]

    @kb.add("c-c")
    def _(event) -> None:
        event.app.exit(exception=KeyboardInterrupt())

    @kb.add("c-d", filter=is_empty)
    def _(event) -> None:
        now = time.monotonic()
        if now < exit_armed["until"]:
            event.app.exit(exception=EOFError())
            return
        exit_armed["until"] = now + EXIT_CONFIRM_SECONDS
        # redraw when the window closes so the normal hint comes back
        asyncio.get_running_loop().call_later(EXIT_CONFIRM_SECONDS + 0.05, event.app.invalidate)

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
                Window(FormattedTextControl(hint_fragments), height=1),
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
        self._completer = SlashCompleter(SLASH_COMMANDS, self._model_completions, PERMISSION_MODES)
        self.workspace = workspace.resolve()
        self.permission_mode = normalize_mode(loop.config.permissions.mode)
        if loop.approvals is not None:
            loop.approvals.handler = self._approve
        loop.clarify_handler = self._clarify
        self.model = model
        self.agent_id = agent_id
        self.console = Console()
        self.history: list[dict] = []
        self.session_counter = 0
        self._history_path = coloop_home() / "history"
        self._history_path.parent.mkdir(parents=True, exist_ok=True)
        self._input_history = FileHistory(str(self._history_path))
        self._esc: EscWatcher | None = None  # active only while a run is in progress

    @property
    def store(self):
        return self.loop.store

    def _new_session(self, session_id: str | None = None) -> RunContext:
        self.history = []
        self.session_counter += 1
        return RunContext(
            run_id="",
            session_id=session_id or uuid.uuid4().hex,
            agent_id=self.agent_id,
            workspace=self.workspace,
            permission_mode=self.permission_mode,
            history=self.history,
        )

    def load_session(self, session_id: str) -> RunContext:
        """Rebuild a RunContext from the store: transcript, latest checkpoint and usage totals."""
        return restore_session(self.store, self._new_session(session_id))

    def _model_label(self) -> str:
        return self.model.split(":", 1)[1] if ":" in self.model else self.model

    async def _read_input(self) -> str:
        return await build_input_app(
            self._input_history, self._model_label(), self._completer, self.permission_mode
        ).run_async()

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

    # ------------------------------------------------------------------ approvals
    async def _approve(self, req: ApprovalRequest) -> str:
        """Ask the human about a risky tool call (called by ApprovalService, one at a time)."""
        self.console.print()
        self.console.print(f"[bold yellow]⚠ 需要确认[/bold yellow] [dim]({escape(req.tool)})[/dim]")
        if req.command:
            self.console.print(f"  [bold]{escape(req.command)}[/bold]", soft_wrap=True)
        elif req.summary:
            self.console.print(f"  {escape(req.summary)}", soft_wrap=True)
        self.console.print(f"  [dim]原因：{escape(req.reason)}[/dim]")
        if not self.interactive:
            self.console.print("  [red]✗ 非交互终端，已拒绝[/red]\n")
            return DENY
        rows = [
            PickerRow("允许本次"),
            PickerRow("本会话内允许同类操作", f"规则：{req.rule}"),
            PickerRow("拒绝", "告诉模型换一种做法"),
        ]
        with self._esc.paused() if self._esc else contextlib.nullcontext():
            idx = await build_picker_app("允许执行吗？", rows, initial=0, color_depth=_color_depth()).run_async()
        answer = {0: ALLOW_ONCE, 1: ALLOW_SESSION}.get(idx, DENY)
        label = {ALLOW_ONCE: "[green]✓ 已允许本次[/green]", ALLOW_SESSION: "[green]✓ 本会话内允许同类操作[/green]",
                 DENY: "[red]✗ 已拒绝[/red]"}[answer]
        self.console.print(f"  {label}")
        return answer

    # ------------------------------------------------------------------ clarify
    async def _clarify(self, question: str, options: list[str]) -> str | None:
        """Answer a model's clarify() question; None when nobody can answer."""
        self.console.print()
        self.console.print(f"[bold {LIGHT_BLUE}]? {escape(question)}[/]")
        if not self.interactive:
            self.console.print("  [dim]（非交互终端，跳过）[/dim]")
            return None
        with self._esc.paused() if self._esc else contextlib.nullcontext():
            answer: str | None
            if options:
                rows = [PickerRow(o) for o in options] + [PickerRow("其他…", "自己输入")]
                idx = await build_picker_app("请选择", rows, initial=0, color_depth=_color_depth()).run_async()
                if idx is None:
                    answer = None
                elif idx < len(options):
                    answer = options[idx]
                else:
                    answer = await self._ask_text()
            else:
                answer = await self._ask_text()
        if answer:
            self.console.print(f"  [dim]→ {escape(answer)}[/dim]")
        else:
            self.console.print("  [dim]（未回答）[/dim]")
        return answer

    async def _ask_text(self) -> str | None:
        session: PromptSession[str] = PromptSession(style=PROMPT_STYLE, color_depth=_color_depth())
        try:
            text = await session.prompt_async([("class:prompt", "  › ")])
        except (EOFError, KeyboardInterrupt):
            return None
        return text.strip() or None

    # ------------------------------------------------------------------ /memory /skills
    def _cmd_memory(self, arg: str) -> None:
        mem = self.loop.memory
        if mem is None:
            self.console.print("[yellow]记忆未启用（[memory] enabled = false）[/yellow]\n")
            return
        parts = arg.split()
        if parts[:1] == ["forget"]:
            origin = parts[1] if len(parts) > 1 else ""
            if origin not in ("untrusted", "agent", "owner"):
                self.console.print("[red]用法：/memory forget <untrusted|agent|owner>[/red]\n")
                return
            n = mem.forget(origin)
            self._rc.memory_snapshot = None  # next turn sees the cleaned memory
            self.console.print(f"已删除 {n} 条来源为 {origin} 的记忆\n")
            return
        self.console.print(f"[dim]记忆目录：{escape(str(mem.root))}[/dim]")
        stats = mem.stats()
        if not stats:
            self.console.print("[dim]还没有任何记忆。告诉我“记住……”即可保存。[/dim]\n")
            return
        labels = {"user": "USER.md 用户画像", "memory": "MEMORY.md 长期知识", "daily": "daily/ 每日笔记"}
        for target in ("user", "memory"):
            entries = mem.entries(target)
            if not entries:
                continue
            self.console.print(f"[bold {LIGHT_BLUE}]{labels[target]}[/]")
            for e in entries:
                tag = {"owner": "", "agent": " [dim]· agent[/dim]", "untrusted": " [yellow]· untrusted[/yellow]"}
                self.console.print(f"  - {escape(e.content)}{tag.get(e.origin, '')}")
        if "daily" in stats:
            n = sum(stats["daily"].values())
            self.console.print(f"[bold {LIGHT_BLUE}]{labels['daily']}[/] [dim]{n} 条（用 memory_search 检索）[/dim]")
        totals = {o: sum(s.get(o, 0) for s in stats.values()) for o in ("owner", "agent", "untrusted")}
        self.console.print(f"[dim]来源：owner {totals['owner']} · agent {totals['agent']} · "
                           f"untrusted {totals['untrusted']}[/dim]\n")

    def _cmd_skills(self) -> None:
        reg = self.loop.skills
        if reg is None:
            self.console.print("[yellow]技能未启用（[skills] enabled = false）[/yellow]\n")
            return
        reg.scan(set(self.loop.registry.names()))
        self._rc.skills_snapshot = None  # pick up changes from the next message
        if not reg.skills:
            self.console.print("[dim]没有技能。把含 SKILL.md 的目录放到 ~/.coloop/skills/ 或 <工作区>/.coloop/skills/[/dim]\n")
        for s in reg.skills.values():
            state = "" if s.available else f" [yellow](不可用：缺少工具 {', '.join(s.missing_tools)})[/yellow]"
            self.console.print(f"  [bold]{escape(s.name)}[/bold] [dim]{s.source}[/dim]{state}  {escape(s.description)}")
        for s in reg.shadowed:
            self.console.print(f"  [dim]{escape(s.name)} ({s.source}) 被同名高优先级技能覆盖：{escape(str(s.path))}[/dim]")
        for err in reg.errors:
            self.console.print(f"  [red]加载失败：{escape(err)}[/red]")
        self.console.print()

    # ------------------------------------------------------------------ /permissions
    async def _cmd_permissions(self, arg: str) -> None:
        parts = arg.split()
        save = any(p in ("--default", "-d") for p in parts)
        parts = [p for p in parts if p not in ("--default", "-d")]
        modes = list(PERMISSION_MODES)
        if parts:
            mode = parts[0].lower().replace("-", "_")
            if mode not in PERMISSION_MODES:
                self.console.print(f"[red]未知权限模式 {escape(parts[0])}，可选：{', '.join(modes)}[/red]\n")
                return
        elif self.interactive:
            rows = [PickerRow(m, ("当前 · " if m == self.permission_mode else "") + d) for m, d in PERMISSION_MODES.items()]
            idx = await build_picker_app("选择权限模式", rows, initial=modes.index(self.permission_mode),
                                         color_depth=_color_depth()).run_async()
            if idx is None:
                self.console.print("[dim]已取消[/dim]\n")
                return
            mode = modes[idx]
        else:
            self.console.print(f"当前权限模式：[bold {LIGHT_BLUE}]{self.permission_mode}[/]")
            for m, d in PERMISSION_MODES.items():
                mark = "●" if m == self.permission_mode else " "
                self.console.print(f" {mark} {m:<10} [dim]{escape(d)}[/dim]")
            self.console.print()
            return
        self.permission_mode = mode
        self._rc.permission_mode = mode  # takes effect from the next run (frozen per run)
        self.loop.config.permissions.mode = mode
        self.console.print(f"权限模式：[bold {LIGHT_BLUE}]{mode}[/] [dim]{escape(PERMISSION_MODES[mode])}[/dim]")
        if save:
            cfg = load_config()
            cfg.permissions.mode = mode
            self.console.print(f"[dim]已保存为默认：{escape(str(save_config(cfg)))}[/dim]")
        self.console.print()

    # ------------------------------------------------------------------ /resume
    async def _cmd_resume(self, arg: str) -> None:
        if self.store is None:
            self.console.print("[yellow]会话存储未启用（[storage] enabled = false）[/yellow]\n")
            return
        target = arg.strip()
        if target:
            info = self.store.find_session(target)
            if info is None:
                self.console.print(f"[red]找不到会话 {escape(target)}（或前缀不唯一）[/red]\n")
                return
        else:
            sessions = [s for s in self.store.list_sessions(limit=20) if s.id != self._rc.session_id]
            if not sessions:
                self.console.print("[dim]没有可恢复的历史会话[/dim]\n")
                return
            if not self.interactive:
                for i, si in enumerate(sessions, 1):
                    self.console.print(f" {i}. {si.id[:8]}  {escape(si.title or '(无标题)')}  "
                                       f"[dim]{si.message_count} 条 · {_ago(si.updated_at)}[/dim]")
                self.console.print("[dim]用 /resume <会话ID前缀> 恢复[/dim]\n")
                return
            rows = [PickerRow(si.title or "(无标题)", self._session_meta(si)) for si in sessions]
            idx = await build_picker_app("恢复会话", rows, initial=0, color_depth=_color_depth()).run_async()
            if idx is None:
                self.console.print("[dim]已取消[/dim]\n")
                return
            info = sessions[idx]
        self._resume(info.id)

    def _session_meta(self, si) -> str:
        parts = [f"{si.message_count} 条", _ago(si.updated_at), si.id[:8]]
        if si.workspace and Path(si.workspace) != self.workspace:
            parts.append(si.workspace)
        return " · ".join(parts)

    def _resume(self, session_id: str) -> None:
        if self.loop.approvals is not None:
            self.loop.approvals.reset_session(self._rc.session_id)
        rc = self._rc = self.load_session(session_id)
        info = self.store.get_session(session_id)
        self.console.print(f"已恢复会话 [bold {LIGHT_BLUE}]{escape(info.title or session_id[:8])}[/] "
                           f"[dim]（{len(rc.history)} 条消息{'，含压缩摘要' if rc.checkpoint else ''}）[/dim]")
        recap = [m for m in rc.history if m.get("role") in ("user", "assistant") and m.get("content")][-4:]
        for m in recap:
            text = " ".join(str(m["content"]).split())
            text = text if len(text) <= 100 else text[:99] + "…"
            prefix = "›" if m["role"] == "user" else " "
            self.console.print(f"[dim]{prefix} {escape(text)}[/dim]")
        self.console.print()

    # ------------------------------------------------------------------ /compact /usage
    async def _cmd_compact(self, guidance: str) -> None:
        rc = self._rc
        before = self.loop.context_tokens(rc)
        try:
            with self.console.status("[dim]正在压缩上下文…[/dim]", spinner="dots"):
                cp = await self.loop.compact(rc, guidance=guidance.strip() or None)
        except Exception as exc:  # noqa: BLE001
            self.console.print(f"[red]压缩失败：{escape(str(exc)[:200])}[/red]\n")
            return
        if cp is None:
            self.console.print("[dim]没有可压缩的内容（对话太短，或摘要未能缩小上下文）[/dim]\n")
            return
        after = self.loop.context_tokens(rc)
        self.console.print(f"已压缩：上下文 ~{before:,} → ~{after:,} tokens，"
                           f"前 {cp.covered} 条消息并入摘要（原始记录仍保存）\n")

    def _cmd_usage(self) -> None:
        rc = self._rc
        t = rc.totals
        ctx = self.loop.context_tokens(rc)
        win = self.loop.window(rc)
        pct = ctx / win * 100 if win else 0
        threshold = self.loop.config.context.compact_threshold
        lines = [
            ("模型", self.model),
            ("会话", rc.session_id[:8] + ("" if self.store else "（未持久化）")),
            ("权限模式", self.permission_mode),
            ("运行 / 轮次", f"{t.get('runs', 0)} 次 / {t.get('turns', 0)} 轮"),
            ("输入 / 输出 tokens", f"{t.get('input_tokens', 0):,} / {t.get('output_tokens', 0):,}"),
            ("上下文占用", f"~{ctx:,} / {win:,} tokens（{pct:.1f}%，{threshold:.0%} 时自动压缩）"),
            ("压缩次数", str(t.get("compactions", 0))),
        ]
        for k, v in lines:
            pad = " " * max(1, 20 - cell_len(k))  # display width, so CJK labels line up
            self.console.print(f"  [dim]{k}[/dim]{pad}{escape(v)}")
        self.console.print()

    def _echo_user(self, text: str) -> None:
        self.console.print(f"[bold {LIGHT_BLUE}]›[/] {escape(text)}")
        self.console.print()

    async def _run_one(self, rc: RunContext, text: str, abort: asyncio.Event) -> None:
        printed_text = False
        names: dict[str, str] = {}  # call_id -> tool name
        async for ev in self.loop.run(rc, text, abort=abort):
            if isinstance(ev, SubagentEvent):
                self._render_subagent(ev)
                continue
            if isinstance(ev, MessageDelta):
                self.console.print(ev.text, end="", markup=False, highlight=False, soft_wrap=True)
                printed_text = True
            elif isinstance(ev, ToolStarted):
                if printed_text:
                    self.console.print()
                    printed_text = False
                names[ev.call_id] = ev.name
                args = "" if ev.name == "todo" else escape(ev.args_summary[:120])
                self.console.print(f"[dim]⏺ {escape(ev.name)}  {args}[/dim]")
            elif isinstance(ev, ToolFinished) and ev.ok and names.get(ev.call_id) == "todo":
                for line in render_todos(rc.todos).splitlines():
                    style = "dim" if line.startswith(("☑", "(")) else ""
                    self.console.print(f"  [{style}]{escape(line)}[/{style}]" if style else f"  {escape(line)}")
            elif isinstance(ev, ToolFinished):
                status = "ok" if ev.ok else "failed"
                preview = escape(ev.result_preview.replace("\n", " ")[:120])
                color = "dim" if ev.ok else "red"
                self.console.print(f"[{color}]  ↳ {status} ({ev.duration_ms}ms) {preview}[/{color}]")
            elif isinstance(ev, ContextCompacted):
                if printed_text:
                    self.console.print()
                    printed_text = False
                self.console.print(f"[dim]⟳ 上下文已自动压缩：~{ev.before_tokens:,} → ~{ev.after_tokens:,} tokens[/dim]")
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
            elif ev.kind == "run_aborted":
                if printed_text:
                    self.console.print()
                self.console.print("[dim]已中断当前回复[/dim]\n")
            elif ev.kind == "run_failed":
                if printed_text:
                    self.console.print()
                detail = escape(str(getattr(ev, "error", getattr(ev, "reason", ""))))
                self.console.print(f"[red]{ev.kind}: {detail}[/red]")
                self.console.print()

    def _render_subagent(self, ev: SubagentEvent) -> None:
        """Child-run progress as an indented tree: start, tool calls, result."""
        child, meta = ev.event, ev.meta
        pad = "  " * int(meta.get("depth", 1))
        tag = f"[{int(meta.get('task_index', 0)) + 1}]"
        if child.kind == "run_started":
            self.console.print(f"[dim]{pad}↳ 子任务 {tag} {escape(str(meta.get('task', ''))[:80])}[/dim]")
        elif isinstance(child, ToolStarted):
            self.console.print(f"[dim]{pad}  ⏺ {escape(child.name)}  {escape(child.args_summary[:80])}[/dim]")
        elif isinstance(child, ToolFinished) and not child.ok:
            self.console.print(f"[red]{pad}  ↳ failed {escape(child.result_preview[:80])}[/red]")
        elif isinstance(child, RunFinished):
            text = " ".join(child.text.split())[:100]
            self.console.print(f"[dim]{pad}  ✓ {tag} {escape(text)}[/dim]")
        elif child.kind in ("run_failed", "run_aborted"):
            detail = getattr(child, "error", "") or getattr(child, "reason", "")
            self.console.print(f"[red]{pad}  ✗ {tag} {escape(str(detail)[:100])}[/red]")
        elif isinstance(child, SubagentEvent):  # grandchild events: nest one level deeper
            self._render_subagent(child)

    async def run(self, resume_id: str | None = None) -> None:
        started = time.monotonic()
        self._rc = self._new_session()
        print_banner(
            self.console,
            version=__version__,
            model=f"{self._model_label()} · {self.permission_mode}",
            workspace=self.workspace,
            history_path=self._history_path,
            max_turns=self.loop.config.agent.max_turns,
        )
        if resume_id and self.store is not None:
            self._resume(resume_id)
        prefetch = asyncio.create_task(self._prefetch_models())
        try:
            await self._loop_forever()
        finally:
            prefetch.cancel()
            self.print_exit_summary(time.monotonic() - started)

    def print_exit_summary(self, wall_seconds: float) -> None:
        saved_id = can_continue = None
        if self.store is not None:
            with contextlib.suppress(Exception):
                info = self.store.get_session(self._rc.session_id)
                saved_id = info.id if info and info.message_count else None
                can_continue = self.store.latest_session(self.workspace) is not None
        self.console.print()
        self.console.print(build_exit_summary(self.loop.meter, wall_seconds, saved_id, bool(can_continue),
                                              self.workspace), end="")

    async def _loop_forever(self) -> None:
        while True:
            rc = self._rc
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
            if text == "/permissions" or text.startswith("/permissions "):
                await self._cmd_permissions(text[len("/permissions"):])
                continue
            if text == "/resume" or text.startswith("/resume "):
                await self._cmd_resume(text[len("/resume"):])
                continue
            if text == "/compact" or text.startswith("/compact "):
                await self._cmd_compact(text[len("/compact"):])
                continue
            if text == "/usage":
                self._cmd_usage()
                continue
            if text == "/memory" or text.startswith("/memory "):
                self._cmd_memory(text[len("/memory"):])
                continue
            if text == "/skills":
                self._cmd_skills()
                continue
            if text in ("/new", "/reset"):
                if self.loop.approvals is not None:
                    self.loop.approvals.reset_session(rc.session_id)
                self._rc = self._new_session()
                self.console.print("[dim]new session[/dim]")
                self.console.print()
                continue
            if _looks_like_command(text):
                self.console.print(f"[yellow]未知命令 {escape(text.split()[0])}[/yellow]，输入 [bold]/[/bold] 查看可用命令\n")
                continue
            abort = asyncio.Event()
            ev_loop = asyncio.get_running_loop()
            installed = False
            with contextlib.suppress(NotImplementedError, RuntimeError, ValueError):
                ev_loop.add_signal_handler(signal.SIGINT, abort.set)  # Ctrl+C interrupts the reply only
                installed = True
            self._esc = EscWatcher(abort.set)  # Esc interrupts the running task
            if self.interactive:
                self._esc.start()
            try:
                await self._run_one(rc, text, abort)
            except asyncio.CancelledError:
                self.console.print("\n[dim]已中断[/dim]")
            finally:
                self._esc.stop()
                self._esc = None
                if installed:
                    ev_loop.remove_signal_handler(signal.SIGINT)


_COMMAND_RE = re.compile(r"^/[A-Za-z][\w-]*$")


def _looks_like_command(text: str) -> bool:
    """``/foo`` or ``/foo args`` — but not a path such as ``/tmp/x 是什么``."""
    return bool(_COMMAND_RE.match(text.split()[0]))


def _fmt_ctx(tokens: int) -> str:
    if tokens >= 1_000_000:
        return f"{tokens / 1_048_576:.0f}M ctx" if tokens % 1_048_576 == 0 else f"{tokens / 1_000_000:.1f}M ctx"
    return f"{tokens // 1000}K ctx"


def _ago(iso: str) -> str:
    try:
        then = datetime.fromisoformat(iso)
    except ValueError:
        return iso
    secs = (datetime.now(then.tzinfo) - then).total_seconds()
    if secs < 60:
        return "刚刚"
    if secs < 3600:
        return f"{int(secs // 60)} 分钟前"
    if secs < 86400:
        return f"{int(secs // 3600)} 小时前"
    return then.astimezone().strftime("%m-%d %H:%M")


async def run_repl(
    loop: AgentLoop,
    workspace: Path,
    model: str,
    provider_factory: ProviderFactory | None = None,
    resume_id: str | None = None,
) -> None:
    await Repl(loop, workspace, model, provider_factory=provider_factory).run(resume_id=resume_id)
