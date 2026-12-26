"""Shell execution tool: exec."""
from __future__ import annotations

import asyncio
import contextlib
import os
from pathlib import Path

from pydantic import BaseModel

from coloop.tools.base import ToolContext, tool

_MAX_OUTPUT = 20_000


class ExecArgs(BaseModel):
    command: str
    timeout_s: float = 60.0
    cwd: str | None = None


@tool(name="exec", description="Run a shell command in the workspace and return exit code + combined output.", capability="exec", timeout_s=120.0)
async def exec_tool(ctx: ToolContext, args: ExecArgs) -> str:
    ws = str((ctx.workspace or Path.cwd()).resolve())
    cwd = ws
    if args.cwd:
        cand = (Path(ws) / args.cwd).resolve()
        try:
            cand.relative_to(Path(ws))
            cwd = str(cand)
        except ValueError:
            return f"error: cwd outside workspace: {args.cwd}"

    env = _clean_env()
    try:
        proc = await asyncio.create_subprocess_shell(
            args.command,
            cwd=cwd,
            env=env,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.STDOUT,
            start_new_session=True,
        )
    except OSError as exc:
        return f"error: cannot start command: {exc}"

    try:
        out, _ = await asyncio.wait_for(proc.communicate(), timeout=args.timeout_s)
    except asyncio.CancelledError:  # user interrupt: don't leave the command running
        _kill_group(proc)
        raise
    except TimeoutError:
        try:
            os.killpg(proc.pid, 9)
        except (ProcessLookupError, PermissionError):
            proc.kill()
        try:
            await proc.wait()
        except Exception:  # noqa: BLE001, S110
            pass
        return f"error: timeout after {args.timeout_s:g}s (process killed): {args.command}"

    text = (out or b"").decode("utf-8", errors="replace")
    if len(text) > _MAX_OUTPUT:
        text = text[:_MAX_OUTPUT] + "\n… [truncated]"
    return f"exit_code={proc.returncode}\n{text}"


def _kill_group(proc: asyncio.subprocess.Process) -> None:
    try:
        os.killpg(proc.pid, 9)
    except (ProcessLookupError, PermissionError):
        with contextlib.suppress(ProcessLookupError):
            proc.kill()


def _clean_env() -> dict[str, str]:
    """Pass through a minimal environment (no API keys/secrets)."""
    keep = {"PATH", "HOME", "USER", "SHELL", "LANG", "LC_ALL", "TERM", "TMPDIR", "PWD"}
    env = {k: v for k, v in os.environ.items() if k in keep}
    env.setdefault("PATH", "/usr/local/bin:/usr/bin:/bin:/opt/homebrew/bin")
    return env
