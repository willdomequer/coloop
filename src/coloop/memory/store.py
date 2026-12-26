"""File-backed memory: MEMORY.md (knowledge), USER.md (user profile), daily/YYYY-MM-DD.md (notes).

Every entry is one Markdown bullet; metadata lives in HTML comments on the same line::

    - 用户偏好黑色主题 <!-- origin: owner --> <!-- importance: 7 --> <!-- trigger: 主题, theme --> <!-- created: 2026-12-26 -->

Provenance (``origin``) is owner (the user said it), agent (inferred) or untrusted (derived from
web/tool output). Comment markers are stripped from entry text, so content cannot forge its tag.
Lines written by hand without metadata count as owner entries.
"""
from __future__ import annotations

import math
import re
from collections import Counter
from dataclasses import dataclass, field
from datetime import date, datetime
from pathlib import Path

ORIGINS = ("owner", "agent", "untrusted")
CORE_FILES = {"memory": "MEMORY.md", "user": "USER.md"}
HEADERS = {
    "memory": "# MEMORY — 长期知识（项目事实、决定、环境信息）\n\n",
    "user": "# USER — 用户画像与偏好\n\n",
}
UNTRUSTED_LABEL = "（来源：不可信内容）"
HALF_LIFE_DAYS = 30.0

_META_RE = re.compile(r"<!--\s*([a-z_]+)\s*:\s*(.*?)\s*-->")
_COMMENT_RE = re.compile(r"<!--.*?-->")
_CJK_RE = re.compile(r"[\u2e80-\u9fff\uf900-\ufaff]+")
_WORD_RE = re.compile(r"[a-z0-9_][a-z0-9_.\-]*")


class MemoryOpError(ValueError):
    """A memory operation was rejected (limit reached, ambiguous match, bad target)."""


@dataclass
class MemoryEntry:
    target: str  # memory | user | daily
    path: Path
    line: int  # 1-based
    content: str
    origin: str = "owner"
    importance: int = 5
    triggers: list[str] = field(default_factory=list)
    created: date | None = None

    def render(self) -> str:
        """The bullet line as stored on disk."""
        meta = [f"<!-- origin: {self.origin} -->", f"<!-- importance: {self.importance} -->"]
        if self.triggers:
            meta.append(f"<!-- trigger: {', '.join(self.triggers)} -->")
        if self.created:
            meta.append(f"<!-- created: {self.created.isoformat()} -->")
        return f"- {self.content} {' '.join(meta)}"

    def display(self) -> str:
        """Entry text as shown to the model."""
        return self.content + (UNTRUSTED_LABEL if self.origin == "untrusted" else "")


@dataclass
class SearchResult:
    entry: MemoryEntry
    score: float


def clean_text(text: str) -> str:
    """Single line, no HTML comment markers (so text can't smuggle metadata)."""
    text = _COMMENT_RE.sub("", text).replace("<!--", "").replace("-->", "")
    return " ".join(text.split())


def tokenize(text: str) -> list[str]:
    """Lowercase ASCII words + CJK bigrams (single chars for 1-char runs)."""
    low = text.lower()
    tokens = _WORD_RE.findall(_CJK_RE.sub(" ", low))
    for run in _CJK_RE.findall(low):
        tokens += [run] if len(run) == 1 else [run[i:i + 2] for i in range(len(run) - 1)]
    return tokens


def parse_line(line: str) -> tuple[str, dict[str, str]] | None:
    """``(content, meta)`` for an entry line; None for headings, blanks and comment-only lines."""
    raw = line.strip()
    if not raw or raw.startswith("#"):
        return None
    meta = {k.lower(): v for k, v in _META_RE.findall(raw)}
    body = clean_text(raw)
    if body.startswith(("- ", "* ")):
        body = body[2:].strip()
    elif body in ("-", "*"):
        return None
    return (body, meta) if body else None


class MemoryStore:
    def __init__(self, root: Path, memory_chars: int = 8000, user_chars: int = 4000):
        self.root = root
        self.limits = {"memory": memory_chars, "user": user_chars}
        self._cache: dict[Path, tuple[float, list[MemoryEntry]]] = {}

    # ------------------------------------------------------------------ paths
    def path_for(self, target: str, day: date | None = None) -> Path:
        if target in CORE_FILES:
            return self.root / CORE_FILES[target]
        if target == "daily":
            return self.root / "daily" / f"{(day or date.today()).isoformat()}.md"
        raise MemoryOpError(f"unknown memory target {target!r} (use memory, user or daily)")

    def files(self) -> list[tuple[str, Path]]:
        out = [(t, self.root / name) for t, name in CORE_FILES.items()]
        daily = self.root / "daily"
        if daily.is_dir():
            out += [("daily", p) for p in sorted(daily.glob("*.md"), reverse=True)]
        return [(t, p) for t, p in out if p.is_file()]

    # ------------------------------------------------------------------ reading
    def entries(self, target: str | None = None) -> list[MemoryEntry]:
        out: list[MemoryEntry] = []
        for t, p in self.files():
            if target is None or t == target:
                out += self._entries_of(t, p)
        return out

    def _entries_of(self, target: str, path: Path) -> list[MemoryEntry]:
        try:
            mtime = path.stat().st_mtime
        except OSError:
            return []
        cached = self._cache.get(path)
        if cached and cached[0] == mtime:  # files edited by hand are rescanned by mtime
            return cached[1]
        day = _date_from_name(path) if target == "daily" else None
        out: list[MemoryEntry] = []
        for i, line in enumerate(path.read_text(encoding="utf-8", errors="replace").splitlines(), 1):
            parsed = parse_line(line)
            if parsed is None:
                continue
            content, meta = parsed
            origin = meta.get("origin", "owner")
            out.append(MemoryEntry(
                target=target, path=path, line=i, content=content,
                origin=origin if origin in ORIGINS else "untrusted",
                importance=_clamp_int(meta.get("importance"), 5),
                triggers=[t.strip() for t in meta.get("trigger", "").split(",") if t.strip()],
                created=_parse_date(meta.get("created")) or day,
            ))
        self._cache[path] = (mtime, out)
        return out

    def read(self, target: str, day: date | None = None) -> str:
        p = self.path_for(target, day)
        return p.read_text(encoding="utf-8", errors="replace") if p.is_file() else ""

    def core_block(self, budget: dict[str, int] | None = None) -> str:
        """MEMORY.md + USER.md rendered for the system prompt (metadata stripped, limits applied)."""
        parts = []
        for target, title in (("user", "USER.md — user profile & preferences"),
                              ("memory", "MEMORY.md — long-term knowledge")):
            entries = self.entries(target)
            if not entries:
                continue
            limit = (budget or self.limits)[target]
            lines, used = [], 0
            for e in entries:
                text = f"- {e.display()}"
                if used + len(text) > limit:
                    lines.append("- …（已截断；用 memory_read 查看全文）")
                    break
                lines.append(text)
                used += len(text) + 1
            parts.append(f"## {title}\n" + "\n".join(lines))
        return "\n\n".join(parts)

    # ------------------------------------------------------------------ writing
    def add(
        self,
        target: str,
        content: str,
        origin: str = "agent",
        importance: int = 5,
        triggers: list[str] | None = None,
    ) -> MemoryEntry:
        text = clean_text(content)
        if not text:
            raise MemoryOpError("empty memory content")
        path = self.path_for(target)
        existing = self.entries(target) if target in CORE_FILES else self._entries_of(target, path)
        if any(e.content == text for e in existing):
            raise MemoryOpError(f"already in {path.name}: {text}")
        entry = MemoryEntry(
            target=target, path=path, line=0, content=text,
            origin=origin if origin in ORIGINS else "untrusted",
            importance=max(1, min(10, int(importance))),
            triggers=[clean_text(t).replace(",", " ") for t in (triggers or []) if clean_text(t)][:8],
            created=date.today(),
        )
        current = path.read_text(encoding="utf-8") if path.is_file() else ""
        if not current:
            current = HEADERS.get(target, f"# {path.stem}\n\n")
        updated = current.rstrip("\n") + "\n" + entry.render() + "\n"
        self._check_limit(target, updated)
        self._write(path, updated)
        return entry

    def replace(self, target: str, old: str, new: str, origin: str = "agent") -> MemoryEntry:
        entry = self._find_one(target, old)
        text = clean_text(new)
        if not text:
            raise MemoryOpError("empty replacement; use action=remove to delete an entry")
        entry.content, entry.origin, entry.created = text, origin if origin in ORIGINS else "untrusted", date.today()
        self._rewrite_line(target, entry, entry.render())
        return entry

    def remove(self, target: str, old: str) -> MemoryEntry:
        entry = self._find_one(target, old)
        self._rewrite_line(target, entry, None)
        return entry

    def forget(self, origin: str) -> int:
        """Remove every entry with ``origin`` from all files; returns how many were removed."""
        removed = 0
        for _target, path in self.files():
            lines = path.read_text(encoding="utf-8").splitlines()
            keep = []
            for line in lines:
                parsed = parse_line(line)
                if parsed and parsed[1].get("origin", "owner") == origin:
                    removed += 1
                    continue
                keep.append(line)
            if len(keep) != len(lines):
                self._write(path, "\n".join(keep) + "\n")
        return removed

    def _find_one(self, target: str, needle: str) -> MemoryEntry:
        needle = clean_text(needle)
        if not needle:
            raise MemoryOpError("`old` must identify the entry to change")
        if target == "daily":
            matches = [e for e in self.entries("daily") if needle in e.content]
        else:
            matches = [e for e in self.entries(target) if needle in e.content]
        if not matches:
            raise MemoryOpError(f"no entry in {target} contains: {needle}")
        if len(matches) > 1:
            shown = "; ".join(m.content[:60] for m in matches[:5])
            raise MemoryOpError(f"{len(matches)} entries match, be more specific: {shown}")
        return matches[0]

    def _rewrite_line(self, target: str, entry: MemoryEntry, new_line: str | None) -> None:
        lines = entry.path.read_text(encoding="utf-8").splitlines()
        if new_line is None:
            del lines[entry.line - 1]
        else:
            lines[entry.line - 1] = new_line
        text = "\n".join(lines) + "\n"
        if new_line is not None:
            self._check_limit(target, text)
        self._write(entry.path, text)

    def _check_limit(self, target: str, text: str) -> None:
        limit = self.limits.get(target)
        if limit and len(text) > limit:
            raise MemoryOpError(
                f"{CORE_FILES[target]} would exceed its {limit}-character limit ({len(text)}). "
                "Consolidate first: merge related entries with action=replace or delete stale ones with action=remove."
            )

    def _write(self, path: Path, text: str) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        self._cache.pop(path, None)

    # ------------------------------------------------------------------ search & recall
    def search(self, query: str, k: int = 5, include_daily: bool = True, today: date | None = None) -> list[SearchResult]:
        """BM25 relevance × recency (30-day half-life) × importance/5; untrusted entries ×0.5."""
        entries = [e for e in self.entries() if include_daily or e.target != "daily"]
        q = set(tokenize(query))
        if not entries or not q:
            return []
        docs = [Counter(tokenize(e.content + " " + " ".join(e.triggers))) for e in entries]
        n = len(docs)
        avg_len = sum(sum(d.values()) for d in docs) / n or 1.0
        df = Counter(t for d in docs for t in set(d) if t in q)
        today = today or date.today()
        results = []
        for e, d in zip(entries, docs):
            dl = sum(d.values()) or 1
            rel = 0.0
            for t in q:
                tf = d.get(t, 0)
                if tf:
                    idf = math.log(1 + (n - df[t] + 0.5) / (df[t] + 0.5))
                    rel += idf * tf * 2.2 / (tf + 1.2 * (0.25 + 0.75 * dl / avg_len))
            if rel <= 0:
                continue
            age = max(0, (today - e.created).days) if e.created else 0
            recency = max(0.1, 0.5 ** (age / HALF_LIFE_DAYS))
            score = rel * recency * (e.importance / 5) * (0.5 if e.origin == "untrusted" else 1.0)
            results.append(SearchResult(e, score))
        results.sort(key=lambda r: r.score, reverse=True)
        return results[:k]

    def triggered(self, text: str, exclude: str = "", limit: int = 3) -> list[MemoryEntry]:
        """Core entries whose triggers occur in ``text`` (word match for ASCII, substring for CJK).

        Entries already present in ``exclude`` (the injected snapshot) are skipped.
        """
        low = text.lower()
        hits = []
        for e in self.entries("user") + self.entries("memory"):
            if not e.triggers or (exclude and e.content in exclude):
                continue
            for trig in e.triggers:
                t = trig.lower()
                if _CJK_RE.search(t):
                    ok = t in low
                else:
                    ok = re.search(rf"(?<![a-z0-9_]){re.escape(t)}(?![a-z0-9_])", low) is not None
                if ok:
                    hits.append(e)
                    break
        hits.sort(key=lambda e: e.importance, reverse=True)
        return hits[:limit]

    def stats(self) -> dict[str, dict[str, int]]:
        out: dict[str, dict[str, int]] = {}
        for e in self.entries():
            per = out.setdefault(e.target, {o: 0 for o in ORIGINS})
            per[e.origin] = per.get(e.origin, 0) + 1
        return out


def _clamp_int(value: str | None, default: int) -> int:
    try:
        return max(1, min(10, int(str(value).strip())))
    except (TypeError, ValueError):
        return default


def _parse_date(value: str | None) -> date | None:
    if not value:
        return None
    try:
        return datetime.fromisoformat(value.strip()).date()
    except ValueError:
        return None


def _date_from_name(path: Path) -> date | None:
    return _parse_date(path.stem)
