"""Three-tier prompt assembly: stable → context → volatile."""
from __future__ import annotations

import hashlib
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

_STABLE = """You are Coloop, a careful local AI agent running on the user's computer.

Working rules:
- Prefer doing the work with the available tools over guessing; read before you write.
- Keep replies concise and direct. Show results, not process narration.
- Never claim a command or file change succeeded unless the tool output says so.
- If a tool fails, read the error and adapt; do not repeat the same failing call blindly.
- Ask the user with `clarify` only when the answer genuinely blocks progress.
"""

_CONTEXT_FILES = ("AGENTS.md", "CLAUDE.md", ".coloop.md")


@dataclass(slots=True)
class BuiltPrompt:
    tiers: dict[str, str]
    text: str
    hashes: dict[str, str]


def _hash(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()[:16]


class PromptBuilder:
    def __init__(
        self,
        workspace: Path | None,
        agent_name: str = "main",
        session_id: str = "",
        model: str = "",
        extra_context: str | None = None,
    ):
        self.workspace = workspace
        self.agent_name = agent_name
        self.session_id = session_id
        self.model = model
        self.extra_context = extra_context
        self.memory_block = ""  # per-session snapshot, set by the agent loop
        self.skills_block = ""

    def build(self) -> BuiltPrompt:
        stable = _STABLE
        context = self._context_tier()
        volatile = self._volatile_tier()
        tiers = {"stable": stable, "context": context, "volatile": volatile}
        text = "\n\n".join(t for t in (stable, context, volatile) if t)
        return BuiltPrompt(tiers=tiers, text=text, hashes={k: _hash(v) for k, v in tiers.items()})

    def _context_tier(self) -> str:
        parts: list[str] = []
        ws = self.workspace or Path.cwd()
        for name in _CONTEXT_FILES:
            f = ws / name
            if f.is_file():
                try:
                    content = f.read_text(encoding="utf-8", errors="replace").strip()
                except OSError:
                    continue
                if content:
                    parts.append(f"# Project instructions ({name})\n{content[:12_000]}")
        if self.extra_context:
            parts.append(self.extra_context.strip())
        if self.memory_block:
            parts.append(self.memory_block.strip())
        if self.skills_block:
            parts.append(self.skills_block.strip())
        return "\n\n".join(parts)

    def _volatile_tier(self) -> str:
        ws = str((self.workspace or Path.cwd()).resolve())
        now = datetime.now().astimezone().strftime("%Y-%m-%d %H:%M %Z")
        lines = [
            f"Agent: {self.agent_name}",
            f"Current time: {now}",
            f"Working directory: {ws}",
        ]
        if self.model:
            lines.append(f"Model: {self.model}")
        if self.session_id:
            lines.append(f"Session: {self.session_id}")
        return "\n".join(lines)
