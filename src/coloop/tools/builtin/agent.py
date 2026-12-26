"""Agent-level tools: session_search, todo, clarify."""
from __future__ import annotations

from datetime import datetime
from typing import Literal

from pydantic import BaseModel, Field

from coloop.tools.base import ToolContext, tool

TODO_MARKS = {"pending": "☐", "in_progress": "◐", "completed": "☑"}


class SessionSearchArgs(BaseModel):
    query: str = Field(description="keywords; all must appear (space-separated)")
    scope: Literal["all", "current", "others"] = "all"
    limit: int = Field(8, ge=1, le=30)


class TodoItem(BaseModel):
    content: str
    status: Literal["pending", "in_progress", "completed"] = "pending"


class TodoArgs(BaseModel):
    items: list[TodoItem] | None = Field(
        None, description="the complete new list (replaces the old one); omit to just read the list")


class ClarifyArgs(BaseModel):
    question: str
    options: list[str] = Field(default_factory=list, description="optional choices; the user may also answer freely")


@tool(
    name="session_search",
    description="Search past conversations (all saved sessions, including turns compacted away). "
                "Use when the user refers to something discussed earlier.",
    capability="agent",
    parallel_safe=True,
)
async def session_search(ctx: ToolContext, args: SessionSearchArgs) -> str:
    store = ctx.extra.get("store")
    if store is None:
        return "error: session storage is disabled"
    hits = store.search_messages(
        args.query,
        limit=args.limit,
        session_id=ctx.session_id if args.scope == "current" else None,
        exclude_session_id=ctx.session_id if args.scope == "others" else None,
        exclude_run_id=ctx.run_id or None,  # the question being asked right now is not a result
    )
    if not hits:
        return f"no past messages match {args.query!r}"
    lines = ["(matches are highlighted with « »; they are not part of the text)"]
    for h in hits:
        when = _local(h.created_at)
        here = " (this session)" if h.session_id == ctx.session_id else ""
        lines.append(f"[{when} · session {h.session_id[:8]}{here} 「{h.title[:30]}」 · {h.role}] {h.snippet}")
    return "\n".join(lines)


def render_todos(items: list[dict]) -> str:
    if not items:
        return "(todo list is empty)"
    done = sum(1 for i in items if i["status"] == "completed")
    lines = [f"{TODO_MARKS[i['status']]} {i['content']}" for i in items]
    return "\n".join(lines) + f"\n({done}/{len(items)} done)"


@tool(
    name="todo",
    description="Maintain a short task checklist for multi-step work: pass the full list with statuses "
                "(pending / in_progress / completed). Keep exactly one item in_progress while working.",
    capability="agent",
    parallel_safe=False,
)
async def todo(ctx: ToolContext, args: TodoArgs) -> str:
    rc = ctx.extra.get("rc")
    if rc is None:
        return "error: no session context"
    if args.items is not None:
        rc.todos = [i.model_dump() for i in args.items if i.content.strip()]
    return render_todos(rc.todos)


@tool(
    name="clarify",
    description="Ask the user a question and wait for the answer. Use only when the answer genuinely "
                "blocks progress and cannot be found with other tools.",
    capability="agent",
    interactive=True,
    timeout_s=3600,
)
async def clarify(ctx: ToolContext, args: ClarifyArgs) -> str:
    ask = ctx.extra.get("clarify")
    answer = await ask(args.question, args.options) if ask is not None else None
    if answer is None or not str(answer).strip():
        return ("The user is not available to answer (non-interactive run or no reply). "
                "Proceed with the most reasonable assumption and state it explicitly.")
    return f"User answered: {answer}"


def _local(iso: str) -> str:
    try:
        return datetime.fromisoformat(iso).astimezone().strftime("%Y-%m-%d %H:%M")
    except ValueError:
        return iso
