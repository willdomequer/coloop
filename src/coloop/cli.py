"""Coloop CLI: init / run / chat (M0)."""
from __future__ import annotations

import asyncio
import json
from pathlib import Path
from typing import Annotated

import typer
from rich.console import Console

from coloop import __version__
from coloop.config import ColoopConfig, load_config, save_config
from coloop.core.events import MessageDelta, RunFinished, ToolFinished, ToolStarted
from coloop.core.loop import AgentLoop, RunContext
from coloop.core.prompt import PromptBuilder
from coloop.llm.base import Provider
from coloop.llm.providers import ProviderConfigError, make_provider
from coloop.llm.router import ModelRouter
from coloop.paths import coloop_home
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


def _build_loop(cfg: ColoopConfig, workspace: Path, model: str | None) -> tuple[AgentLoop, str]:
    primary = model or cfg.model.primary
    router = ModelRouter(
        primary=(primary, _make_provider(primary)),
        fallback=[(m, _make_provider(m)) for m in cfg.model.fallback],
    )
    registry = ToolRegistry()
    register_all(registry)
    loop = AgentLoop(
        router=router,
        registry=registry,
        workspace=workspace,
        prompt_builder=PromptBuilder(workspace=workspace),
        config=cfg,
    )
    return loop, primary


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
    save_config(cfg, cfg_path)
    console.print(f"initialized {home}")
    console.print(f"config: {cfg_path}  primary={cfg.model.primary}")


@app.command()
def run(
    prompt: Annotated[str, typer.Argument(help="the task or message for the agent")],
    workspace: Annotated[Path, typer.Option("--workspace", "-w", help="working directory")] = Path("."),
    model: Annotated[str | None, typer.Option("--model", "-m", help="override primary model")] = None,
    json_out: Annotated[bool, typer.Option("--json", help="emit events as JSON lines")] = False,
) -> None:
    """Run one task and print the result."""
    cfg = load_config()
    loop, _spec = _build_loop(cfg, workspace.resolve(), model)
    rc = RunContext(run_id="", session_id="oneshot", workspace=workspace.resolve())

    async def _go() -> int:
        final_text = ""
        printed = False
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
                console.print(f"[dim]⏺ {ev.name}  {ev.args_summary[:120]}[/dim]")
            elif isinstance(ev, ToolFinished):
                status = "ok" if ev.ok else "failed"
                preview = ev.result_preview.replace("\n", " ")[:120]
                console.print(f"[{'dim' if ev.ok else 'red'}]  ↳ {status} ({ev.duration_ms}ms) {preview}[/]")
            elif isinstance(ev, RunFinished):
                final_text = ev.text
                if not printed:
                    console.print(ev.text, markup=False, highlight=False)
            elif ev.kind in ("run_failed", "run_aborted"):
                msg = getattr(ev, "error", getattr(ev, "reason", ""))
                console.print(f"[red]{ev.kind}: {msg}[/red]")
                return 1
        return 0 if final_text else 1

    code = asyncio.run(_go())
    raise typer.Exit(code)


@app.command()
def chat(
    workspace: Annotated[Path, typer.Option("--workspace", "-w", help="working directory")] = Path("."),
    model: Annotated[str | None, typer.Option("--model", "-m", help="override primary model")] = None,
) -> None:
    """Interactive REPL (in-process gateway, M0)."""
    cfg = load_config()
    loop, spec = _build_loop(cfg, workspace.resolve(), model)
    from coloop.tui.repl import run_repl

    try:
        asyncio.run(run_repl(loop, workspace.resolve(), spec, provider_factory=make_provider))
    except KeyboardInterrupt:
        pass


def _event_dict(ev) -> dict:
    from dataclasses import asdict

    d = asdict(ev)
    d["kind"] = ev.kind
    return d


def main() -> None:
    app()


if __name__ == "__main__":
    main()
