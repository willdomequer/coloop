"""Permission policy: (tool capability, args, mode) → ALLOW / DENY / ASK."""
from __future__ import annotations

from dataclasses import dataclass
from enum import Enum
from pathlib import Path
from typing import Any

from coloop.security.rules import DANGER, HARDLINE, RuleMatch, analyze_command
from coloop.tools.base import ToolSpec

PERMISSION_MODES: dict[str, str] = {
    "read_only": "只读：禁止写文件和执行命令",
    "ask": "询问：每条命令都需确认",
    "auto": "自动：普通命令直接执行，危险命令需确认（默认）",
    "full": "完全：除硬红线外全部放行",
}
DEFAULT_MODE = "auto"


class Verdict(str, Enum):
    ALLOW = "allow"
    DENY = "deny"
    ASK = "ask"


@dataclass(frozen=True, slots=True)
class Decision:
    verdict: Verdict
    rule: str
    reason: str


def normalize_mode(mode: str | None) -> str:
    m = (mode or DEFAULT_MODE).strip().lower().replace("-", "_")
    return m if m in PERMISSION_MODES else DEFAULT_MODE


def command_of(spec: ToolSpec, args: dict[str, Any]) -> str | None:
    """The shell command an exec-capability tool is about to run (for rules and display)."""
    if spec.capability != "exec":
        return None
    cmd = args.get("command")
    return cmd if isinstance(cmd, str) else None


def _allowlisted(command: str, allow: list[str]) -> bool:
    c = command.strip()
    return any(c == a.strip() or c.startswith(a.strip() + " ") for a in allow if a.strip())


def decide(
    spec: ToolSpec,
    args: dict[str, Any],
    mode: str,
    workspace: Path | None = None,
    allow: list[str] | None = None,
) -> Decision:
    mode = normalize_mode(mode)
    cap = spec.capability

    if cap == "exec":
        command = command_of(spec, args) or ""
        match: RuleMatch = analyze_command(command, workspace)
        if match.verdict == HARDLINE:  # refused in every mode, never asked
            return Decision(Verdict.DENY, match.rule, f"硬红线：{match.reason}")
        if mode == "read_only":
            return Decision(Verdict.DENY, "read_only", "只读模式禁止执行命令")
        if mode == "full":
            return Decision(Verdict.ALLOW, match.rule, match.reason)
        if allow and _allowlisted(command, allow):
            return Decision(Verdict.ALLOW, "allowlist", "命中配置的放行列表")
        if mode == "ask":
            return Decision(Verdict.ASK, match.rule if match.verdict == DANGER else "ask_mode",
                            match.reason if match.verdict == DANGER else "询问模式：执行命令需确认")
        if match.verdict == DANGER:
            return Decision(Verdict.ASK, match.rule, match.reason)
        return Decision(Verdict.ALLOW, match.rule, match.reason)

    if cap == "write":
        if mode == "read_only":
            return Decision(Verdict.DENY, "read_only", "只读模式禁止写文件")
        return Decision(Verdict.ALLOW, "workspace_write", "工作区内写入")

    if cap == "external":
        if mode == "read_only":
            return Decision(Verdict.DENY, "read_only", "只读模式禁止外部副作用")
        if mode == "full":
            return Decision(Verdict.ALLOW, "external", "完全模式")
        return Decision(Verdict.ASK, "external", f"{spec.name} 会产生外部副作用")

    return Decision(Verdict.ALLOW, cap, "只读/网络工具")
