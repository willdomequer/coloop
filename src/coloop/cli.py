"""Coloop CLI: init / run / chat / sessions / audit."""
from __future__ import annotations

import asyncio
import contextlib
import json
import os
from pathlib import Path
from typing import Annotated

import typer
from rich.console import Console
from rich.markup import escape

from coloop import __version__
from coloop.config import ColoopConfig, load_config, save_config
from coloop.core.events import MessageDelta, RunFinished, ToolFinished, ToolStarted
from coloop.core.loop import AgentLoop, RunContext, restore_session
from coloop.core.prompt import PromptBuilder
from coloop.llm.base import Provider
from coloop.llm.providers import ProviderConfigError, make_provider
from coloop.llm.router import ModelRouter
from coloop.memory.store import MemoryStore
from coloop.paths import coloop_home
from coloop.security.policy import PERMISSION_MODES, normalize_mode
from coloop.sessions.repo import SessionStore, new_session_id
from coloop.skills.loader import SkillRegistry
from coloop.tools.approval import ALLOW_ONCE, ApprovalService
from coloop.tools.builtin import register_all
from coloop.tools.registry import ToolRegistry

app = typer.Typer(add_completion=False, help="Coloop — local-first AI agent runtime")
console = Console()

def _make_provider(spec: str) -> Provider:
    try:
        return make_provider(spec)
    except ProviderConfigError as exc:
        console.print(f"[red]{exc}[/red]")
        raise typer.Exit(1) from exc


def _load_config() -> ColoopConfig:
    try:
        return load_config()
    except ValueError as exc:  # invalid TOML / schema: one clear line instead of a traceback
        console.print(f"[red]config error: {exc}[/red]")
        raise typer.Exit(2) from exc


def _open_store(cfg: ColoopConfig) -> SessionStore | None:
    if not cfg.storage.enabled:
        return None
    return SessionStore.open(coloop_home() / "state.db", cfg.storage.fts_tokenizer)


def _build_loop(
    cfg: ColoopConfig,
    workspace: Path,
    model: str | None,
    store: SessionStore | None = None,
    approvals: ApprovalService | None = None,
) -> tuple[AgentLoop, str]:
    primary = model or cfg.model.primary
    router = ModelRouter(
        primary=(primary, _make_provider(primary)),
        fallback=[(m, _make_provider(m)) for m in cfg.model.fallback],
    )
    home = coloop_home()
    memory = (MemoryStore(home / "memory", cfg.memory.memory_chars, cfg.memory.user_chars)
              if cfg.memory.enabled else None)
    skills = SkillRegistry(workspace, home) if cfg.skills.enabled else None
    registry = ToolRegistry()
    register_all(registry, memory=memory is not None, skills=skills is not None,
                 workshop=cfg.skills.workshop, sessions=store is not None)
    loop = AgentLoop(
        router=router,
        registry=registry,
        workspace=workspace,
        prompt_builder=PromptBuilder(workspace=workspace),
        config=cfg,
        store=store,
        approvals=approvals or ApprovalService(
            timeout_s=cfg.permissions.approval_timeout_s, allow=cfg.permissions.allow, store=store
        ),
        memory=memory,
        skills=skills,
    )
    return loop, primary


def _check_mode(mode: str | None) -> str | None:
    if mode is None:
        return None
    m = mode.strip().lower().replace("-", "_")
    if m not in PERMISSION_MODES:
        console.print(f"[red]unknown permission mode {mode!r}; choose from: {', '.join(PERMISSION_MODES)}[/red]")
        raise typer.Exit(2)
    return m


def _resolve_session(store: SessionStore | None, session: str | None, cont: bool, workspace: Path) -> str | None:
    """--session ID (prefix ok) or --continue (latest in this workspace) → existing session id."""
    if store is None or not (session or cont):
        return None
    info = store.find_session(session) if session else store.latest_session(workspace)
    if info is None:
        console.print(f"[red]no session found: {session or 'nothing to continue in ' + str(workspace)}[/red]")
        raise typer.Exit(1)
    return info.id


@app.command()
def version() -> None:
    """Print the Coloop version."""
    console.print(f"coloop {__version__}")


@app.command()
def init(
    model: Annotated[str | None, typer.Option("--model", "-m", help="primary model, e.g. openai:gpt-4o-mini")] = None,
    force: Annotated[bool, typer.Option("--force", help="overwrite an existing config")] = False,
) -> None:
    """Create the Coloop state directory and default config."""
    home = coloop_home()
    cfg_path = home / "coloop.toml"
    home.mkdir(parents=True, exist_ok=True)
    (home / "memory").mkdir(exist_ok=True)
    if cfg_path.exists() and not force:
        console.print(f"config already exists: {cfg_path} (use --force to overwrite)")
        return
    cfg = ColoopConfig()
    if model:
        cfg.model.primary = model
    from coloop.gateway.app import new_token

    cfg.gateway.token = new_token()
    save_config(cfg, cfg_path)
    with contextlib.suppress(OSError):
        os.chmod(cfg_path, 0o600)  # holds the gateway token
    console.print(f"initialized {home}")
    console.print(f"config: {cfg_path}  primary={cfg.model.primary}")


@app.command()
def run(
    prompt: Annotated[str, typer.Argument(help="the task or message for the agent")],
    workspace: Annotated[Path, typer.Option("--workspace", "-w", help="working directory")] = Path("."),
    model: Annotated[str | None, typer.Option("--model", "-m", help="override primary model")] = None,
    json_out: Annotated[bool, typer.Option("--json", help="emit events as JSON lines")] = False,
    yes: Annotated[bool, typer.Option("--yes", "-y", help="auto-approve risky commands (hardline still refused)")] = False,
    permission_mode: Annotated[
        str | None, typer.Option("--permission-mode", "-p", help="read_only | ask | auto | full")
    ] = None,
    session: Annotated[str | None, typer.Option("--session", "-s", help="continue a session by id (prefix ok)")] = None,
    cont: Annotated[bool, typer.Option("--continue", "-c", help="continue the latest session in this workspace")] = False,
) -> None:
    """Run one task and print the result. Risky commands are denied unless --yes."""
    cfg = _load_config()
    ws = workspace.resolve()
    mode = _check_mode(permission_mode) or normalize_mode(cfg.permissions.mode)
    store = _open_store(cfg)
    sid = _resolve_session(store, session, cont, ws)

    async def auto_yes(req):
        return ALLOW_ONCE

    approvals = ApprovalService(handler=auto_yes if yes else None, timeout_s=cfg.permissions.approval_timeout_s,
                                allow=cfg.permissions.allow, store=store)
    loop, _spec = _build_loop(cfg, ws, model, store, approvals)
    rc = RunContext(run_id="", session_id=sid or new_session_id(), workspace=ws, permission_mode=mode)
    if sid and store is not None:
        restore_session(store, rc)

    async def _go() -> int:
        final_text = ""
        printed = False
        hinted = False
        async for ev in loop.run(rc, prompt):
            if json_out:
                typer.echo(json.dumps(_event_dict(ev), ensure_ascii=False, default=str))
                if isinstance(ev, RunFinished):
                    final_text = ev.text
                elif ev.kind in ("run_failed", "run_aborted"):
                    return 1
                continue
            if isinstance(ev, MessageDelta):
                console.print(ev.text, end="", markup=False, highlight=False, soft_wrap=True)
                printed = True
            elif isinstance(ev, ToolStarted):
                if printed:
                    console.print()
                    printed = False
                console.print(f"[dim]⏺ {escape(ev.name)}  {escape(ev.args_summary[:120])}[/dim]")
            elif isinstance(ev, ToolFinished):
                status = "ok" if ev.ok else "failed"
                preview = escape(ev.result_preview.replace("\n", " ")[:120])
                console.print(f"[{'dim' if ev.ok else 'red'}]  ↳ {status} ({ev.duration_ms}ms) {preview}[/]")
                if not ev.ok and "non-interactive mode" in ev.result_preview and not hinted:
                    hinted = True
                    console.print("[yellow]  ⚠ 该操作需要人工确认，非交互模式已拒绝；确需执行请加 --yes[/yellow]")
            elif isinstance(ev, RunFinished):
                final_text = ev.text
                if not printed:
                    console.print(ev.text, markup=False, highlight=False)
            elif ev.kind in ("run_failed", "run_aborted"):
                msg = getattr(ev, "error", getattr(ev, "reason", ""))
                console.print(f"[red]{ev.kind}: {escape(str(msg))}[/red]")
                return 1
        return 0 if final_text else 1

    code = asyncio.run(_go())
    if store is not None:
        store.close()
    raise typer.Exit(code)


@app.command()
def chat(
    workspace: Annotated[Path, typer.Option("--workspace", "-w", help="working directory")] = Path("."),
    model: Annotated[str | None, typer.Option("--model", "-m", help="override primary model")] = None,
    cont: Annotated[bool, typer.Option("--continue", "-c", help="continue the latest session in this workspace")] = False,
    session: Annotated[
        str | None, typer.Option("--resume", "--session", "-s", "-r", help="resume a session by id (prefix ok)")
    ] = None,
    permission_mode: Annotated[
        str | None, typer.Option("--permission-mode", "-p", help="read_only | ask | auto | full")
    ] = None,
    remote: Annotated[bool, typer.Option("--remote", help="connect to a running gateway instead of in-process")] = False,
    url: Annotated[str | None, typer.Option("--url", help="gateway ws URL (default: the running local gateway)")] = None,
) -> None:
    """Interactive REPL (in-process by default; --remote talks to `coloop gateway start`)."""
    if remote or url:
        _chat_remote(url, session)
        return
    cfg = _load_config()
    ws = workspace.resolve()
    mode = _check_mode(permission_mode)
    if mode:
        cfg.permissions.mode = mode
    store = _open_store(cfg)
    sid = _resolve_session(store, session, cont, ws)
    loop, spec = _build_loop(cfg, ws, model, store)
    from coloop.tui.repl import run_repl

    try:
        asyncio.run(run_repl(loop, ws, spec, provider_factory=make_provider, resume_id=sid))
    except KeyboardInterrupt:
        pass
    finally:
        if store is not None:
            store.close()


def _chat_remote(url: str | None, session: str | None) -> None:
    _need_gateway_extra()
    from coloop.gateway.client import GatewayClient, GatewayError, ws_url
    from coloop.gateway.server import read_running
    from coloop.tui.remote import RemoteRepl

    cfg = _load_config()
    if url is None:
        info = read_running()
        url = ws_url(info.host, info.port) if info else ws_url(cfg.gateway.bind, cfg.gateway.port)
    token = os.environ.get("COLOOP_GATEWAY_TOKEN") or cfg.gateway.token

    async def go() -> None:
        client = GatewayClient(url, token, name="cli")
        try:
            await client.connect()
        except GatewayError as exc:
            console.print(f"[red]gateway refused the connection: {exc.message}[/red]")
            raise typer.Exit(1) from exc
        except OSError as exc:
            console.print(f"[red]cannot reach gateway at {url} ({exc}); start it with: coloop gateway start[/red]")
            raise typer.Exit(1) from exc
        try:
            await RemoteRepl(client, session).run()
        finally:
            await client.close()

    with contextlib.suppress(KeyboardInterrupt):
        asyncio.run(go())


@app.command()
def sessions(
    limit: Annotated[int, typer.Option("--limit", "-n", help="how many to show")] = 20,
    workspace: Annotated[Path | None, typer.Option("--workspace", "-w", help="only this workspace")] = None,
) -> None:
    """List saved conversations (newest first)."""
    store = _open_store(_load_config())
    if store is None:
        console.print("storage disabled")
        return
    rows = store.list_sessions(limit=limit, workspace=workspace.resolve() if workspace else None)
    if not rows:
        console.print("no sessions yet")
    for si in rows:
        console.print(f"{si.id[:8]}  {_local(si.updated_at)[:16]}  {si.message_count:>4} msgs  "
                      f"{si.title or '(untitled)'}  [dim]{si.workspace or ''}[/dim]", highlight=False)
    store.close()


@app.command()
def audit(limit: Annotated[int, typer.Option("--limit", "-n", help="how many entries")] = 30) -> None:
    """Show the action audit ledger (tool calls, approvals, policy denials; no content)."""
    store = _open_store(_load_config())
    if store is None:
        console.print("storage disabled")
        return
    for r in reversed(store.list_audit(limit)):
        color = "red" if r["verdict"] in ("deny", "timeout", "non_interactive", "error") else "dim"
        console.print(
            f"[{color}]{_local(r['ts'])}  {r['kind']:<12} {r['tool'] or '':<10} "
            f"{r['verdict'] or '':<20} {r['rule'] or '':<16} {r['detail'] or ''}[/{color}]",
            highlight=False,
        )
    store.close()


def _local(iso: str) -> str:
    """UTC ISO timestamp from the store → local ``YYYY-MM-DD HH:MM:SS``."""
    from datetime import datetime

    try:
        return datetime.fromisoformat(iso).astimezone().strftime("%Y-%m-%d %H:%M:%S")
    except ValueError:
        return iso


gateway_app = typer.Typer(help="Run and manage the long-lived gateway (WebSocket + web console).",
                          no_args_is_help=True)
app.add_typer(gateway_app, name="gateway")


def _need_gateway_extra() -> None:
    try:
        import fastapi  # noqa: F401
        import uvicorn  # noqa: F401
        import websockets  # noqa: F401
    except ImportError as exc:
        console.print("[red]gateway dependencies missing: uv sync --extra gateway[/red]")
        raise typer.Exit(1) from exc


def build_gateway(cfg: ColoopConfig, workspace: Path, model: str | None = None):
    from coloop.gateway.runtime import Gateway

    store = _open_store(cfg)
    loop, _ = _build_loop(cfg, workspace, model, store)
    gw = Gateway(loop, workspace=workspace, provider_factory=make_provider,
                 max_concurrent_runs=cfg.gateway.max_concurrent_runs, collect_window_s=cfg.gateway.collect_window_s)
    return gw, store


@gateway_app.command("start")
def gateway_start(
    workspace: Annotated[Path, typer.Option("--workspace", "-w", help="working directory for agent runs")] = Path("."),
    host: Annotated[str | None, typer.Option("--host", help="bind address (default from config: 127.0.0.1)")] = None,
    port: Annotated[int | None, typer.Option("--port", help="port (default 18790)")] = None,
    model: Annotated[str | None, typer.Option("--model", "-m", help="override primary model")] = None,
    open_browser: Annotated[bool, typer.Option("--open", help="open the web console in a browser")] = False,
    verbose: Annotated[bool, typer.Option("--verbose", "-v", help="uvicorn info logs")] = False,
) -> None:
    """Run the gateway in the foreground (Ctrl+C drains running turns, then stops)."""
    _need_gateway_extra()
    from coloop.gateway.server import ensure_token, is_loopback, read_running, serve

    cfg = _load_config()
    host = host or cfg.gateway.bind
    port = port or cfg.gateway.port
    running = read_running()
    if running is not None:
        console.print(f"[yellow]gateway already running (pid {running.pid}) on {running.host}:{running.port}[/yellow]")
        raise typer.Exit(1)
    token = ensure_token(cfg)
    if not is_loopback(host):
        console.print(f"[yellow]⚠ binding to non-loopback address {host}: anyone who can reach it needs the token. "
                      "Prefer an SSH tunnel or a reverse proxy with TLS.[/yellow]")
    gw, store = build_gateway(cfg, workspace.resolve(), model)
    url = _dashboard_url(host, port, token)
    console.print(f"[bold]Coloop gateway[/bold] {__version__}  ws://{host}:{port}/ws")
    console.print(f"  model {cfg.model.primary if not model else model} · workspace {workspace.resolve()}")
    console.print(f"  web console: {url}")
    if open_browser:
        import webbrowser

        webbrowser.open(url)
    try:
        serve(gw, host, port, token, "info" if verbose else "warning")
    finally:
        if store is not None:
            store.close()


@gateway_app.command("status")
def gateway_status() -> None:
    """Show whether a gateway is running, and its live status."""
    _need_gateway_extra()
    from coloop.gateway.client import GatewayClient, ws_url
    from coloop.gateway.server import read_running

    info = read_running()
    if info is None:
        console.print("gateway: not running")
        raise typer.Exit(1)
    cfg = _load_config()

    async def go():
        c = GatewayClient(ws_url(info.host, info.port), cfg.gateway.token, name="status")
        await c.connect()
        try:
            return await c.request("status")
        finally:
            await c.close()

    try:
        st = asyncio.run(go())
    except Exception as exc:
        console.print(f"gateway pid {info.pid} on {info.host}:{info.port} but not answering: {exc}")
        raise typer.Exit(1) from exc
    console.print(f"gateway: running · pid {info.pid} · {info.host}:{info.port} · up {st['uptimeS']}s · "
                  f"{st['clients']} client(s) · model {st['model']}", highlight=False)
    for key, s in st["sessions"].items():
        console.print(f"  {key[:8]}  {s['status']}  queued {s['queued']}", highlight=False)


@gateway_app.command("stop")
def gateway_stop() -> None:
    """Stop the running gateway (graceful: running turns get up to 10 s)."""
    from coloop.gateway.server import stop_running

    if stop_running():
        console.print("gateway stopped")
    else:
        console.print("gateway: not running")


def _dashboard_url(host: str, port: int, token: str) -> str:
    from urllib.parse import quote

    h = "127.0.0.1" if host in ("0.0.0.0", "::") else host
    return f"http://{h}:{port}/#token={quote(token)}"


@app.command()
def dashboard(
    open_browser: Annotated[bool, typer.Option("--open/--no-open", help="open in the default browser")] = True,
) -> None:
    """Print (and open) the web console URL of the running gateway, with the token in the URL fragment."""
    from coloop.gateway.server import read_running

    cfg = _load_config()
    info = read_running()
    host, port = (info.host, info.port) if info else (cfg.gateway.bind, cfg.gateway.port)
    if info is None:
        console.print("[yellow]gateway is not running; start it with: coloop gateway start[/yellow]")
    if not cfg.gateway.token:
        console.print("[red]no gateway token yet; run coloop gateway start once[/red]")
        raise typer.Exit(1)
    url = _dashboard_url(host, port, cfg.gateway.token)
    console.print(url, highlight=False)
    if open_browser and info is not None:
        import webbrowser

        webbrowser.open(url)


def _event_dict(ev) -> dict:
    from dataclasses import asdict

    d = asdict(ev)
    d["kind"] = ev.kind
    return d


def main() -> None:
    app()


if __name__ == "__main__":
    main()
