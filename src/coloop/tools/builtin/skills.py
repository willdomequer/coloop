"""Skill tools: skill_list, skill_view, skill_manage (opt-in workshop)."""
from __future__ import annotations

import shutil
from datetime import datetime
from pathlib import Path
from typing import Literal

from pydantic import BaseModel, Field

from coloop.skills.loader import NAME_RE, SkillError, SkillRegistry, parse_frontmatter
from coloop.tools.base import ToolContext, tool

MAX_VIEW_CHARS = 30_000


def _registry(ctx: ToolContext) -> SkillRegistry:
    reg = ctx.extra.get("skills")
    if reg is None:
        raise RuntimeError("skills are disabled")
    return reg


class SkillListArgs(BaseModel):
    pass


class SkillViewArgs(BaseModel):
    name: str
    file: str | None = Field(None, description="optional file inside the skill directory, e.g. references/api.md")


class SkillManageArgs(BaseModel):
    action: Literal["create", "patch", "delete"]
    name: str
    content: str = Field("", description="create: the full SKILL.md text including frontmatter")
    old: str = Field("", description="patch: exact text to replace in SKILL.md")
    new: str = Field("", description="patch: replacement text")


@tool(name="skill_list", description="List available skills with their source and description.",
      capability="agent", parallel_safe=True)
async def skill_list(ctx: ToolContext, args: SkillListArgs) -> str:
    reg = _registry(ctx)
    if not reg.skills:
        return "no skills installed"
    lines = []
    for s in reg.skills.values():
        state = "" if s.available else f" (unavailable: needs {', '.join(s.missing_tools)})"
        lines.append(f"- {s.name} [{s.source}]{state}: {s.description}")
    return "\n".join(lines)


@tool(name="skill_view", description="Read a skill's full instructions (SKILL.md) or one of its bundled files.",
      capability="agent", parallel_safe=True)
async def skill_view(ctx: ToolContext, args: SkillViewArgs) -> str:
    reg = _registry(ctx)
    skill = reg.get(args.name)
    if skill is None:
        return f"error: unknown skill {args.name!r}. Available: {', '.join(reg.skills) or '(none)'}"
    if args.file:
        target = (skill.path / args.file).resolve()
        try:
            target.relative_to(skill.path.resolve())
        except ValueError:
            return f"error: {args.file!r} is outside the skill directory"
        if not target.is_file():
            return f"error: no file {args.file!r} in skill {skill.name}"
        return target.read_text(encoding="utf-8", errors="replace")[:MAX_VIEW_CHARS]
    text = skill.body()[:MAX_VIEW_CHARS]
    files = skill.files()
    extra = f"\n\n---\nSkill directory: {skill.path}\n"
    if files:
        extra += "Bundled files (read with skill_view(name, file=...); run scripts by absolute path):\n"
        extra += "\n".join(f"- {f}" for f in files)
    return text + extra


@tool(
    name="skill_manage",
    description="Create, patch or delete a learned skill in ~/.coloop/skills/learned (versions are kept).",
    capability="agent",
    parallel_safe=False,
)
async def skill_manage(ctx: ToolContext, args: SkillManageArgs) -> str:
    reg = _registry(ctx)
    if ctx.extra.get("untrusted") and args.action != "delete":
        return ("error: refused — this turn used network content; skills derived from untrusted input "
                "could carry injected instructions. Ask the user to confirm in a new message.")
    if not NAME_RE.match(args.name):
        return f"error: invalid skill name {args.name!r} (lowercase letters, digits, - and _)"
    target = reg.learned_dir / args.name
    md = target / "SKILL.md"
    existing = reg.get(args.name)
    if args.action in ("patch", "delete") and not md.is_file():
        where = f" (it is a {existing.source} skill; only learned skills can be changed)" if existing else ""
        return f"error: no learned skill {args.name!r}{where}"

    if args.action == "create":
        if md.is_file():
            return f"error: learned skill {args.name!r} exists; use action=patch"
        text = args.content
    elif args.action == "patch":
        current = md.read_text(encoding="utf-8")
        if not args.old or args.old not in current:
            return "error: `old` text not found in SKILL.md"
        text = current.replace(args.old, args.new, 1)
    else:
        _snapshot(reg, args.name, md)
        shutil.rmtree(target)
        reg.scan(_tools(ctx))
        return f"deleted learned skill {args.name} (a copy is kept in .history)"

    try:
        meta, body = parse_frontmatter(text)
    except SkillError as exc:
        return f"error: {exc}"
    if str(meta.get("name", args.name)) != args.name:
        return f"error: frontmatter name {meta.get('name')!r} must equal {args.name!r}"
    if not str(meta.get("description") or "").strip() or not body:
        return "error: SKILL.md needs a description in the frontmatter and instructions in the body"
    if md.is_file():
        _snapshot(reg, args.name, md)
    target.mkdir(parents=True, exist_ok=True)
    md.write_text(text if text.endswith("\n") else text + "\n", encoding="utf-8")
    reg.scan(_tools(ctx))
    shadow = reg.get(args.name)
    note = f" (note: shadowed by the {shadow.source} skill of the same name)" if shadow and shadow.source != "learned" else ""
    return f"{'created' if args.action == 'create' else 'patched'} skill {args.name} at {md}{note}"


def _snapshot(reg: SkillRegistry, name: str, md: Path) -> None:
    hist = reg.learned_dir / ".history" / name
    hist.mkdir(parents=True, exist_ok=True)
    stamp = datetime.now().strftime("%Y%m%d-%H%M%S-%f")
    shutil.copy2(md, hist / f"{stamp}.md")


def _tools(ctx: ToolContext) -> set[str] | None:
    names = ctx.extra.get("tool_names")
    return set(names) if names else None
