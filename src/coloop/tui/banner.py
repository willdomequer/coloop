"""Welcome banner shown when `coloop chat` starts (CodeBuddy CLI style).

╭─── Coloop v0.1.0 ───────────────────────────────────────────╮
│        <logo>        │ Tips for getting started               │
│                      │ …                                      │
│                      │ ────────────────────────────────────── │
│                      │ Recent activity                        │
│                      │ …                                      │
│                      │ ────────────────────────────────────── │
│                      │ hy4 · max 40 turns                     │
│                      │ /path/to/workspace                     │
╰──────────────────────────────────────────────────────────────╯
"""
from __future__ import annotations

from pathlib import Path

from rich import box
from rich.console import Console, Group, RenderableType
from rich.panel import Panel
from rich.rule import Rule
from rich.table import Table
from rich.text import Text

LIGHT_BLUE = "#8ec5ff"
MUTED = "#7a8696"

# A loop: a ring with an arrow head, drawn with full blocks.
LOGO = """\
    ██████████
  ███        ███
 ██    ████    ██
 ██   ██  ██   ██
 ██    ████    ██
  ███        ██▶
    ██████████"""

TIPS = (
    "在工作区放一个 AGENTS.md 写项目约定，Coloop 会自动读取",
    "/model 切换模型 · /resume 恢复会话 · /compact 压缩上下文 · /help 帮助",
    "说“记住…”跨会话生效（/memory 查看）· 技能放在 ~/.coloop/skills（/skills 查看）",
)

NARROW_WIDTH = 72  # below this the logo column is dropped


def recent_activity(history_path: Path, limit: int = 3) -> list[str]:
    """Most recent distinct inputs from the prompt history file, newest first."""
    if not history_path.exists():
        return []
    from prompt_toolkit.history import FileHistory

    seen: set[str] = set()
    out: list[str] = []
    for entry in FileHistory(str(history_path)).load_history_strings():
        line = " ".join(entry.split())
        if not line or line in seen:
            continue
        seen.add(line)
        out.append(line)
        if len(out) >= limit:
            break
    return out


def short_path(path: Path, max_len: int) -> str:
    """``~``-relative path; if still too long keep the tail: ``…/parent/leaf``."""
    text = str(path)
    home = str(Path.home())
    if text == home or text.startswith(home + "/"):
        text = "~" + text[len(home):]
    if len(text) <= max_len:
        return text
    return "…" + text[-(max_len - 1):] if max_len > 1 else "…"


def _line(text: str, style: str = "") -> Text:
    return Text(text, style=style, no_wrap=True, overflow="ellipsis")


def build_banner(
    version: str,
    model: str,
    workspace: Path,
    recent: list[str],
    width: int,
    max_turns: int | None = None,
) -> RenderableType:
    right: list[RenderableType] = [_line("Tips for getting started", f"bold {LIGHT_BLUE}")]
    right += [_line(t) for t in TIPS]
    right.append(Rule(style=MUTED))
    right.append(_line("Recent activity", f"bold {LIGHT_BLUE}"))
    right += [_line(r) for r in recent] or [_line("暂无记录", MUTED)]
    right.append(Rule(style=MUTED))
    status = model + (f" · max {max_turns} turns" if max_turns else "")
    right.append(_line(status, MUTED))
    # panel borders + padding (4) and, when wide, logo column + divider + gaps (~33)
    avail = width - 4 - (0 if width < NARROW_WIDTH else 33)
    right.append(_line(short_path(workspace, max(10, avail)), MUTED))
    right_group = Group(*right)

    if width < NARROW_WIDTH:
        body: RenderableType = right_group
    else:
        grid = Table.grid(padding=(0, 1), expand=True)
        grid.add_column(justify="center", vertical="middle", width=30)
        grid.add_column(width=1)
        grid.add_column(ratio=1, overflow="ellipsis")
        divider = Text("\n".join("│" for _ in range(len(right))), style=MUTED)
        grid.add_row(Text(LOGO, style=f"bold {LIGHT_BLUE}"), divider, right_group)
        body = grid

    return Panel(
        body,
        title=f"[bold {LIGHT_BLUE}]Coloop[/] [{MUTED}]v{version}[/]",
        title_align="left",
        border_style=LIGHT_BLUE,
        box=box.ROUNDED,
        padding=(0, 1),
    )


def print_banner(
    console: Console,
    version: str,
    model: str,
    workspace: Path,
    history_path: Path,
    max_turns: int | None = None,
) -> None:
    console.print(
        build_banner(
            version=version,
            model=model,
            workspace=workspace,
            recent=recent_activity(history_path),
            width=console.width,
            max_turns=max_turns,
        )
    )
    console.print()
