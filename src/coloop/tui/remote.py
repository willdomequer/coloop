"""``coloop chat --remote``: the same terminal UI, driven over the gateway WebSocket.

The gateway owns sessions, runs, approvals and storage; this client only sends ``chat.send`` and
renders the event stream. Approvals / clarify questions arrive as events and are answered with
``approval.respond`` / ``clarify.respond`` (any other client may answer first — whoever is first wins).
"""
from __future__ import annotations

import asyncio
import contextlib
import sys
import time
from pathlib import Path
from typing import Any

from prompt_toolkit.history import FileHistory
from rich.console import Console
from rich.markup import escape

from coloop import __version__
from coloop.gateway.client import GatewayClient, GatewayError
from coloop.paths import coloop_home
from coloop.tui.banner import print_banner
from coloop.tui.keys import EscWatcher
from coloop.tui.repl import LIGHT_BLUE, _color_depth, _looks_like_command, build_input_app
from coloop.tui.widgets import SLASH_COMMANDS, PickerRow, SlashCompleter, build_picker_app

REMOTE_COMMANDS = {k: v for k, v in SLASH_COMMANDS.items()
                   if k in ("/model", "/permissions", "/resume", "/compact", "/usage", "/new", "/help", "/exit")}
REMOTE_HELP = """远程模式：会话、运行与审批都在 Gateway 上，多个客户端可同时连接同一会话。

/model [名称]          切换 Gateway 的主模型
/permissions [模式]    切换本会话权限模式（下一次运行生效）
/resume [ID前缀]       打开 Gateway 上的历史会话
/compact [要求]        压缩当前会话上下文
/usage                 用量与上下文占用
/new                   新会话
/exit                  断开（Gateway 与正在运行的任务不受影响）

运行中按 Esc 中断当前任务。
"""
APPROVAL_LABELS = {"allow_once": "允许本次", "allow_session": "本会话内允许同类操作", "deny": "拒绝"}


class RemoteRepl:
    def __init__(self, client: GatewayClient, session_key: str | None = None, console: Console | None = None):
        self.client = client
        self.console = console or Console(highlight=False)
        self.session_key = session_key
        self.hello = client.hello
        self.model = str(self.hello.get("model", ""))
        self.mode = str(self.hello.get("permissionMode", ""))
        self.interactive = sys.stdin.isatty() and sys.stdout.isatty()
        hist = coloop_home() / "history"
        hist.parent.mkdir(parents=True, exist_ok=True)
        self._history_path = hist
        self._input_history = FileHistory(str(hist))
        self._models: list[tuple[str, str]] = []
        self._completer = SlashCompleter(REMOTE_COMMANDS, lambda: self._models)
        self._printed = False
        self._run_done: asyncio.Event | None = None
        self._run_id: str | None = None
        self._esc: EscWatcher | None = None
        self._prompts: asyncio.Queue[dict[str, Any]] = asyncio.Queue()
        client.on_event(self._on_event)

    # ------------------------------------------------------------------ events
    def _mine(self, p: dict[str, Any]) -> bool:
        return p.get("sessionKey") == self.session_key

    async def _on_event(self, frame: dict[str, Any]) -> None:
        ev, p = frame.get("event"), frame.get("payload") or {}
        if ev == "agent" and self._mine(p):
            self._render_agent(p)
        elif ev in ("approval", "clarify") and self._mine(p) and p.get("phase") == "request":
            await self._prompts.put({"kind": ev, **p})
        elif ev == "compaction" and self._mine(p):
            self._newline()
            self.console.print(f"[dim]⟳ 上下文已压缩：~{p['beforeTokens']:,} → ~{p['afterTokens']:,} tokens[/dim]")
        elif ev == "gateway" and p.get("phase") == "config":
            cfg = p.get("config") or {}
            self.model = (cfg.get("model") or {}).get("primary", self.model)
        elif ev == "gateway" and p.get("phase") in ("draining", "stop"):
            self.console.print(f"\n[yellow]Gateway {p['phase']}[/yellow]")

    def _newline(self) -> None:
        if self._printed:
            self.console.print()
            self._printed = False

    def _render_agent(self, p: dict[str, Any]) -> None:
        stream, phase = p.get("stream"), p.get("phase")
        if stream == "assistant":
            self.console.print(p.get("delta", ""), end="", markup=False, soft_wrap=True)
            self._printed = True
        elif stream == "tool" and phase == "start":
            self._newline()
            self.console.print(f"[dim]⏺ {escape(p.get('name', ''))}  {escape(str(p.get('args', ''))[:120])}[/dim]")
        elif stream == "tool" and phase == "end":
            ok = p.get("ok")
            preview = escape(str(p.get("preview", "")).replace("\n", " ")[:120])
            color = "dim" if ok else "red"
            self.console.print(f"[{color}]  ↳ {'ok' if ok else 'failed'} ({p.get('durationMs', 0)}ms) {preview}[/{color}]")
        elif stream == "steer":
            self._newline()
            self.console.print(f"[dim]↪ 已插入：{escape(p.get('text', ''))}[/dim]")
        elif stream == "lifecycle" and phase == "start":
            self._run_id = p.get("runId")
        elif stream == "lifecycle" and phase in ("end", "error", "aborted"):
            if phase == "end":
                if not self._printed and p.get("text"):
                    self.console.print(p["text"], markup=False)
                self._newline()
                u = p.get("usage") or {}
                self.console.print(f"\n[dim]  [{u.get('turns', 0)} turns · in {u.get('input_tokens', 0)} · "
                                   f"out {u.get('output_tokens', 0)}][/dim]\n")
            elif phase == "error":
                self._newline()
                self.console.print(f"[red]run_failed: {escape(str(p.get('error', '')))}[/red]\n")
            else:
                self._newline()
                self.console.print("[dim]已中断当前回复[/dim]\n")
            if self._run_done is not None and p.get("runId") == self._run_id:
                self._run_done.set()

    # ------------------------------------------------------------------ prompts
    async def _answer_prompts(self) -> None:
        while True:
            req = await self._prompts.get()
            try:
                if req["kind"] == "approval":
                    await self._approve(req)
                else:
                    await self._clarify(req)
            except GatewayError as exc:  # someone else answered first, or it expired
                self.console.print(f"  [dim]{escape(exc.message)}[/dim]")

    async def _approve(self, p: dict[str, Any]) -> None:
        self._newline()
        self.console.print(f"\n[bold yellow]⚠ 需要确认[/bold yellow] [dim]({escape(p.get('tool', ''))})[/dim]")
        self.console.print(f"  [bold]{escape(p.get('command') or p.get('summary') or '')}[/bold]", soft_wrap=True)
        self.console.print(f"  [dim]原因：{escape(p.get('reason', ''))}[/dim]")
        options = list(p.get("options") or ["deny"])
        if not self.interactive:
            choice = "deny"
        else:
            rows = [PickerRow(APPROVAL_LABELS.get(o, o)) for o in options]
            with self._esc.paused() if self._esc else contextlib.nullcontext():
                idx = await build_picker_app("允许执行吗？", rows, 0, color_depth=_color_depth()).run_async()
            choice = options[idx] if idx is not None else "deny"
        await self.client.request("approval.respond", {"approvalId": p["approvalId"], "choice": choice})
        mark = "[red]✗ 已拒绝[/red]" if choice == "deny" else f"[green]✓ {APPROVAL_LABELS.get(choice, choice)}[/green]"
        self.console.print(f"  {mark}")

    async def _clarify(self, p: dict[str, Any]) -> None:
        self._newline()
        self.console.print(f"\n[bold {LIGHT_BLUE}]? {escape(p.get('question', ''))}[/]")
        options = list(p.get("options") or [])
        answer = None
        if self.interactive and options:
            with self._esc.paused() if self._esc else contextlib.nullcontext():
                idx = await build_picker_app("请选择", [PickerRow(o) for o in options], 0,
                                             color_depth=_color_depth()).run_async()
            answer = options[idx] if idx is not None else None
        elif self.interactive:
            from prompt_toolkit import PromptSession

            with self._esc.paused() if self._esc else contextlib.nullcontext(), contextlib.suppress(
                    EOFError, KeyboardInterrupt):
                answer = (await PromptSession().prompt_async("  › ")).strip() or None
        await self.client.request("clarify.respond", {"clarifyId": p["clarifyId"], "answer": answer})
        self.console.print(f"  [dim]→ {escape(answer or '（未回答）')}[/dim]")

    # ------------------------------------------------------------------ commands
    async def _ensure_session(self) -> str:
        if not self.session_key:
            self.session_key = (await self.client.request("sessions.create"))["sessionKey"]
        return self.session_key

    async def _send(self, text: str) -> None:
        key = await self._ensure_session()
        self._run_done = asyncio.Event()
        r = await self.client.request("chat.send", {"sessionKey": key, "text": text, "mode": "followup"})
        self._run_id = r.get("runId")
        self._esc = EscWatcher(lambda: asyncio.ensure_future(
            self.client.request("chat.abort", {"sessionKey": key})))
        if self.interactive:
            self._esc.start()
        try:
            done = asyncio.ensure_future(self._run_done.wait())
            closed = asyncio.ensure_future(self.client.closed.wait())
            await asyncio.wait({done, closed}, return_when=asyncio.FIRST_COMPLETED)
            for t in (done, closed):
                t.cancel()
            if self.client.closed.is_set():
                self.console.print("\n[red]与 Gateway 的连接已断开[/red]")
        finally:
            self._esc.stop()
            self._esc = None

    async def _resume(self, arg: str) -> None:
        if arg:
            key = arg
        else:
            rows = (await self.client.request("sessions.list", {"limit": 20}))["sessions"]
            rows = [r for r in rows if r["sessionKey"] != self.session_key and r["messages"]]
            if not rows:
                self.console.print("[dim]Gateway 上没有其他会话[/dim]\n")
                return
            if not self.interactive:
                for r in rows:
                    self.console.print(f" {r['sessionKey'][:8]}  {escape(r['title'] or '(无标题)')}")
                return
            idx = await build_picker_app("恢复会话", [PickerRow(r["title"] or "(无标题)",
                                                             f"{r['messages']} 条 · {r['sessionKey'][:8]} · {r['status']}")
                                                   for r in rows], 0, color_depth=_color_depth()).run_async()
            if idx is None:
                return
            key = rows[idx]["sessionKey"]
        h = await self.client.request("chat.history", {"sessionKey": key})
        self.session_key = h["sessionKey"]
        self.console.print(f"已打开会话 [bold {LIGHT_BLUE}]{escape(h.get('title') or key[:8])}[/] "
                           f"[dim]（{len(h['items'])} 项 · {h['status']}）[/dim]")
        for it in [i for i in h["items"] if i["role"] in ("user", "assistant")][-4:]:
            text = " ".join(it["text"].split())
            self.console.print(f"[dim]{'›' if it['role'] == 'user' else ' '} {escape(text[:100])}[/dim]")
        self.console.print()

    async def _command(self, text: str) -> bool:
        """Handle a slash command; returns False to quit."""
        cmd, _, arg = text.partition(" ")
        arg = arg.strip()
        if cmd == "/exit":
            return False
        if cmd == "/help":
            self.console.print(REMOTE_HELP)
        elif cmd == "/new":
            self.session_key = None
            self.console.print("[dim]new session[/dim]\n")
        elif cmd == "/resume":
            await self._resume(arg)
        elif cmd == "/model":
            if not arg:
                models = (await self.client.request("models.list"))["models"]
                self._models = [(m["id"], "当前" if m["current"] else "") for m in models]
                if not self.interactive:
                    for m in models:
                        self.console.print(f" {'●' if m['current'] else ' '} {m['spec']}")
                    return True
                cur = next((i for i, m in enumerate(models) if m["current"]), 0)
                idx = await build_picker_app("选择模型", [PickerRow(m["spec"], m["description"][:60]) for m in models],
                                             cur, color_depth=_color_depth()).run_async()
                if idx is None:
                    return True
                arg = models[idx]["spec"]
            cfg = await self.client.request("config.set", {"key": "model.primary", "value": arg})
            self.model = cfg["model"]["primary"]
            self.console.print(f"Gateway 主模型：[bold {LIGHT_BLUE}]{escape(self.model)}[/]\n")
        elif cmd == "/permissions":
            if not arg:
                self.console.print(f"当前权限模式：{self.mode}（用 /permissions <read_only|ask|auto|full> 切换）\n")
                return True
            params = {"key": "permissions.mode", "value": arg}
            if self.session_key:
                params["sessionKey"] = self.session_key
            await self.client.request("config.set", params)
            self.mode = arg.replace("-", "_")
            self.console.print(f"权限模式：[bold {LIGHT_BLUE}]{self.mode}[/]（下一次运行生效）\n")
        elif cmd == "/compact":
            if not self.session_key:
                self.console.print("[dim]当前会话为空[/dim]\n")
                return True
            r = await self.client.request("sessions.compact", {"sessionKey": self.session_key, "guidance": arg or None},
                                          timeout=300)
            msg = f"已压缩：~{r['beforeTokens']:,} → ~{r['afterTokens']:,} tokens" if r.get("compacted") else "没有可压缩的内容"
            self.console.print(msg + "\n")
        elif cmd == "/usage":
            if not self.session_key:
                self.console.print("[dim]当前会话为空[/dim]\n")
                return True
            h = await self.client.request("chat.history", {"sessionKey": self.session_key})
            u = h["usage"]
            self.console.print(f"  会话 {self.session_key[:8]} · {u.get('runs', 0)} 次运行 · in {u.get('input_tokens', 0):,} · "
                               f"out {u.get('output_tokens', 0):,} · 上下文 ~{h['contextTokens']:,}/{h['window']:,}\n")
        else:
            self.console.print(f"[yellow]未知命令 {escape(cmd)}[/yellow]，远程模式可用：{' '.join(REMOTE_COMMANDS)}\n")
        return True

    # ------------------------------------------------------------------ main
    async def run(self) -> None:
        started = time.monotonic()
        print_banner(self.console, version=__version__, model=f"{self.model} · remote",
                     workspace=Path(str(self.hello.get("workspace", "."))), history_path=self._history_path)
        self.console.print(f"[dim]已连接 Gateway {escape(self.client.url)}（protocol {self.hello.get('protocol')}）[/dim]\n")
        if self.session_key:
            await self._resume(self.session_key)
        prompts = asyncio.create_task(self._answer_prompts())
        try:
            while not self.client.closed.is_set():
                try:
                    text = (await build_input_app(self._input_history, f"{self.model} · remote", self._completer,
                                                  self.mode).run_async()).strip()
                except (EOFError, KeyboardInterrupt):
                    break
                if not text:
                    continue
                self.console.print(f"[bold {LIGHT_BLUE}]›[/] {escape(text)}\n")
                try:
                    if _looks_like_command(text) and text.split()[0] in REMOTE_COMMANDS | {"/exit": ""}:
                        if not await self._command(text):
                            break
                    elif _looks_like_command(text):
                        await self._command(text)
                    else:
                        await self._send(text)
                except GatewayError as exc:
                    self.console.print(f"[red]{escape(str(exc))}[/red]\n")
        finally:
            prompts.cancel()
            wall = time.monotonic() - started
            self.console.print(f"\n[dim]Disconnected after {wall:.1f}s.[/dim]")
            if self.session_key:
                self.console.print(f"To reopen this session: coloop chat --remote --resume={self.session_key}")

