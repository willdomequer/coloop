"""Skills: directories with a SKILL.md (frontmatter + instructions), loaded from several sources.

Priority (high → low); a name found earlier shadows later ones:
  1. workspace   <ws>/.coloop/skills, <ws>/skills
  2. personal    ~/.coloop/skills
  3. learned     ~/.coloop/skills/learned   (written by skill_manage)
  4. builtin     coloop/skills/builtin

Only the index (``- name: description``) goes into the system prompt; the model reads the
body on demand with ``skill_view`` (progressive disclosure).
"""
from __future__ import annotations

import re
from dataclasses import dataclass, field
from pathlib import Path

BUILTIN_DIR = Path(__file__).parent / "builtin"
NAME_RE = re.compile(r"^[a-z0-9][a-z0-9_-]{0,63}$")
SOURCES = ("workspace", "personal", "learned", "builtin")


class SkillError(ValueError):
    """Invalid SKILL.md or skill operation."""


@dataclass
class Skill:
    name: str
    description: str
    path: Path  # the skill directory
    source: str
    version: str = ""
    requires_tools: list[str] = field(default_factory=list)
    triggers: list[str] = field(default_factory=list)
    available: bool = True
    missing_tools: list[str] = field(default_factory=list)

    @property
    def skill_md(self) -> Path:
        return self.path / "SKILL.md"

    def body(self) -> str:
        return self.skill_md.read_text(encoding="utf-8", errors="replace")

    def files(self, limit: int = 50) -> list[str]:
        out = []
        for p in sorted(self.path.rglob("*")):
            if p.is_file() and p.name != "SKILL.md" and not any(part.startswith(".") for part in p.relative_to(self.path).parts):
                out.append(str(p.relative_to(self.path)))
                if len(out) >= limit:
                    break
        return out


def _scalar(v: str) -> str:
    v = v.strip()
    if len(v) >= 2 and v[0] == v[-1] and v[0] in "\"'":
        return v[1:-1]
    return v


def parse_frontmatter(text: str) -> tuple[dict[str, object], str]:
    """Minimal YAML frontmatter: ``key: value``, ``key: [a, b]``, block lists and ``>``/``|`` blocks."""
    if not text.startswith("---"):
        raise SkillError("SKILL.md must start with a '---' frontmatter block")
    lines = text.splitlines()
    try:
        end = next(i for i in range(1, len(lines)) if lines[i].strip() == "---")
    except StopIteration as exc:
        raise SkillError("unterminated frontmatter (missing closing '---')") from exc
    meta: dict[str, object] = {}
    key: str | None = None
    for raw in lines[1:end]:
        if not raw.strip() or raw.lstrip().startswith("#"):
            continue
        if raw.startswith((" ", "\t")) and key is not None:
            item = raw.strip()
            if item.startswith("- "):
                cur = meta.get(key)
                meta[key] = [*(cur if isinstance(cur, list) else []), _scalar(item[2:])]
            else:  # continuation of a folded/multi-line string
                meta[key] = f"{meta.get(key) or ''} {item}".strip()
            continue
        if ":" not in raw:
            raise SkillError(f"bad frontmatter line: {raw!r}")
        key, value = raw.split(":", 1)
        key, value = key.strip(), value.strip()
        if value.startswith("[") and value.endswith("]"):
            meta[key] = [_scalar(x) for x in value[1:-1].split(",") if x.strip()]
        elif value in (">", "|", ">-", "|-", ""):
            meta[key] = ""
        else:
            meta[key] = _scalar(value)
    return meta, "\n".join(lines[end + 1:]).strip()


def _as_list(v: object) -> list[str]:
    if isinstance(v, list):
        return [str(x) for x in v if str(x).strip()]
    if isinstance(v, str) and v.strip():
        return [x.strip() for x in v.split(",") if x.strip()]
    return []


def load_skill(directory: Path, source: str) -> Skill:
    md = directory / "SKILL.md"
    meta, _body = parse_frontmatter(md.read_text(encoding="utf-8", errors="replace"))
    name = str(meta.get("name") or directory.name).strip()
    desc = " ".join(str(meta.get("description") or "").split())
    if not NAME_RE.match(name):
        raise SkillError(f"invalid skill name {name!r} (lowercase letters, digits, - and _)")
    if not desc:
        raise SkillError(f"skill {name!r} has no description")
    return Skill(
        name=name, description=desc, path=directory, source=source,
        version=str(meta.get("version") or ""),
        requires_tools=_as_list(meta.get("requires_tools")),
        triggers=_as_list(meta.get("triggers")),
    )


class SkillRegistry:
    def __init__(self, workspace: Path | None, home: Path, extra_dirs: list[Path] | None = None):
        self.workspace = workspace
        self.home = home
        self.extra_dirs = list(extra_dirs or [])
        self.skills: dict[str, Skill] = {}
        self.shadowed: list[Skill] = []
        self.errors: list[str] = []

    @property
    def learned_dir(self) -> Path:
        return self.home / "skills" / "learned"

    def source_dirs(self) -> list[tuple[str, Path]]:
        out: list[tuple[str, Path]] = []
        if self.workspace is not None:
            out += [("workspace", self.workspace / ".coloop" / "skills"), ("workspace", self.workspace / "skills")]
        out += [("personal", self.home / "skills"), ("learned", self.learned_dir), ("builtin", BUILTIN_DIR)]
        out += [("plugin", d) for d in self.extra_dirs]
        return out

    def scan(self, available_tools: set[str] | None = None) -> SkillRegistry:
        self.skills, self.shadowed, self.errors = {}, [], []
        for source, root in self.source_dirs():
            if not root.is_dir():
                continue
            for d in sorted(root.iterdir()):
                if not d.is_dir() or not (d / "SKILL.md").is_file():
                    continue
                if source == "personal" and d == self.learned_dir:
                    continue
                try:
                    skill = load_skill(d, source)
                except (SkillError, OSError) as exc:
                    self.errors.append(f"{d}: {exc}")
                    continue
                if available_tools is not None:
                    skill.missing_tools = [t for t in skill.requires_tools if t not in available_tools]
                    skill.available = not skill.missing_tools
                if skill.name in self.skills:
                    self.shadowed.append(skill)
                else:
                    self.skills[skill.name] = skill
        return self

    def get(self, name: str) -> Skill | None:
        return self.skills.get(name)

    def available(self) -> list[Skill]:
        return [s for s in self.skills.values() if s.available]

    def index_block(self) -> str:
        skills = self.available()
        if not skills:
            return ""
        lines = [
            "# Skills",
            (
                "Reusable instructions for specific tasks. When the user's request matches a skill, call "
                "skill_view(name) FIRST and follow its instructions; do not guess its contents."
            ),
        ]
        lines += [f"- {s.name}: {s.description}" for s in skills]
        return "\n".join(lines)
