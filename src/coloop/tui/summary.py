"""Summary printed when the user leaves `coloop chat` (CodeBuddy-style)."""
from __future__ import annotations

import shlex
from pathlib import Path

from rich.text import Text

from coloop.core.usage import UsageMeter

LABEL_WIDTH = 23  # "Total duration (wall): " — values line up in one column


def fmt_duration(seconds: float) -> str:
    if seconds < 60:
        return f"{seconds:.1f}s"
    minutes, secs = divmod(seconds, 60)
    if minutes < 60:
        return f"{int(minutes)}m {secs:.1f}s"
    hours, minutes = divmod(int(minutes), 60)
    return f"{hours}h {minutes}m {int(secs)}s"


def _usage_line(m) -> str:
    return (f"{m.input_tokens:,} input, {m.output_tokens:,} output, "
            f"{m.cache_read_tokens:,} cache read, {m.cache_write_tokens:,} cache write")


def build_exit_summary(
    meter: UsageMeter,
    wall_seconds: float,
    session_id: str | None,
    can_continue: bool,
    workspace: Path | None = None,
) -> Text:
    """``session_id``: the current session if it was saved; ``can_continue``: ``-c`` would find a session.

    ``workspace`` is added as ``-w`` when it differs from the current directory, because both
    ``-c`` and ``--resume`` are run from wherever the user types them.
    """
    out = Text()

    def row(label: str, value: str) -> None:
        out.append(f"{label:<{LABEL_WIDTH}}", style="dim")
        out.append(value + "\n")

    row("Total duration (API):", fmt_duration(meter.api_seconds))
    row("Total duration (wall):", fmt_duration(wall_seconds))
    row("Total code changes:", f"{meter.lines_added:,} lines added, {meter.lines_removed:,} lines removed")
    models = {k: v for k, v in meter.by_model.items() if v.requests or v.input_tokens or v.output_tokens}
    if not models:
        row("Usage by model:", "0 input, 0 output, 0 cache read, 0 cache write")
    else:
        out.append("Usage by model:\n", style="dim")
        width = max(len(k) for k in models) + 1
        for spec, m in models.items():
            out.append(f"    {spec + ':':<{width}}  ", style="dim")
            out.append(_usage_line(m) + "\n")

    ws_flag = ""
    if workspace is not None and workspace.resolve() != Path.cwd().resolve():
        ws_flag = f" -w {shlex.quote(str(workspace))}"
    if session_id or can_continue:
        out.append("\n")
    if session_id:
        out.append("To resume this session: ", style="dim")
        out.append(f"coloop chat --resume={session_id}{ws_flag}\n")
    if can_continue:
        out.append("or resume last session: " if session_id else "To resume last session: ", style="dim")
        out.append(f"coloop chat -c{ws_flag}\n")
    return out
