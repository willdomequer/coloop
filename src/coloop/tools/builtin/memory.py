"""Memory tools: memory_read, memory_write, memory_search."""
from __future__ import annotations

from datetime import date
from typing import Literal

from pydantic import BaseModel, Field

from coloop.memory.store import MemoryOpError, MemoryStore
from coloop.tools.base import ToolContext, tool


def _store(ctx: ToolContext) -> MemoryStore:
    store = ctx.extra.get("memory")
    if store is None:
        raise RuntimeError("memory is disabled")
    return store


class MemoryReadArgs(BaseModel):
    target: Literal["memory", "user", "daily"] = "memory"
    date: str | None = Field(None, description="YYYY-MM-DD for target=daily (default today)")


class MemoryWriteArgs(BaseModel):
    action: Literal["add", "replace", "remove"] = "add"
    target: Literal["memory", "user", "daily"] = Field(
        "memory", description="user = the user's profile/preferences; memory = project facts & decisions; "
                              "daily = short-lived notes for today")
    content: str = Field("", description="add: the fact, one short line. replace: the new text")
    old: str = Field("", description="replace/remove: a unique substring of the existing entry")
    importance: int = Field(5, ge=1, le=10)
    triggers: list[str] = Field(default_factory=list, description="keywords that should recall this entry")
    from_user: bool = Field(False, description="true only if the user stated this fact or asked you to remember it")


class MemorySearchArgs(BaseModel):
    query: str
    k: int = Field(5, ge=1, le=20)
    include_daily: bool = True


@tool(name="memory_read", description="Read a memory file: memory (MEMORY.md), user (USER.md) or a daily note.",
      capability="agent", parallel_safe=True)
async def memory_read(ctx: ToolContext, args: MemoryReadArgs) -> str:
    try:
        day = date.fromisoformat(args.date) if args.date else None
    except ValueError:
        return f"error: invalid date {args.date!r}, use YYYY-MM-DD"
    store = _store(ctx)
    text = store.read(args.target, day)
    return text or f"(empty: {store.path_for(args.target, day).name})"


@tool(
    name="memory_write",
    description=(
        "Save durable memory across sessions. Use target=user for the user's preferences/profile, "
        "target=memory for project facts and decisions, target=daily for today's notes. Keep entries short "
        "and factual; never store secrets. When a file is full, merge or remove old entries first."
    ),
    capability="agent",
    parallel_safe=False,
)
async def memory_write(ctx: ToolContext, args: MemoryWriteArgs) -> str:
    store = _store(ctx)
    # provenance is decided by the runtime, not by the text: any network tool in this turn → untrusted
    origin = "untrusted" if ctx.extra.get("untrusted") else ("owner" if args.from_user else "agent")
    try:
        if args.action == "add":
            e = store.add(args.target, args.content, origin, args.importance, args.triggers)
            verb = "saved"
        elif args.action == "replace":
            e = store.replace(args.target, args.old, args.content, origin)
            verb = "updated"
        else:
            e = store.remove(args.target, args.old)
            return f"removed from {e.path.name}: {e.content}"
    except MemoryOpError as exc:
        return f"error: {exc}"
    note = " (marked untrusted: this turn used network content)" if origin == "untrusted" else ""
    return f"{verb} to {e.path.name} [origin={origin}]: {e.content}{note}"


@tool(name="memory_search", description="Search saved memory (MEMORY.md, USER.md, daily notes) by keywords.",
      capability="agent", parallel_safe=True)
async def memory_search(ctx: ToolContext, args: MemorySearchArgs) -> str:
    results = _store(ctx).search(args.query, args.k, args.include_daily)
    if not results:
        return "no matching memory"
    lines = []
    for r in results:
        e = r.entry
        when = e.created.isoformat() if e.created else "?"
        lines.append(f"- {e.display()}  [{e.path.name}:{e.line} · {e.origin} · {when} · score {r.score:.2f}]")
    return "\n".join(lines)
