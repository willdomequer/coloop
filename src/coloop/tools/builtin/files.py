"""File tools: read_file, write_file, edit_file (workspace-scoped)."""
from __future__ import annotations

from pathlib import Path

from pydantic import BaseModel

from coloop.tools.base import ToolContext, tool


class ReadFileArgs(BaseModel):
    path: str
    offset: int = 0
    limit: int = 2000


class WriteFileArgs(BaseModel):
    path: str
    content: str


class EditFileArgs(BaseModel):
    path: str
    old: str
    new: str


def _resolve(ctx: ToolContext, rel: str) -> Path | None:
    """Resolve a path inside the workspace; return None if it escapes."""
    ws = (ctx.workspace or Path.cwd()).resolve()
    candidate = (ws / rel).resolve()
    try:
        candidate.relative_to(ws)
    except ValueError:
        return None
    return candidate


@tool(name="read_file", description="Read a text file inside the workspace (1-indexed lines, optional offset/limit).", capability="read")
async def read_file(ctx: ToolContext, args: ReadFileArgs) -> str:
    p = _resolve(ctx, args.path)
    if p is None:
        return f"error: path outside workspace: {args.path}"
    if not p.exists() or not p.is_file():
        return f"error: file not found: {args.path}"
    try:
        lines = p.read_text(encoding="utf-8", errors="replace").splitlines()
    except OSError as exc:
        return f"error: cannot read {args.path}: {exc}"
    start = max(0, args.offset)
    chunk = lines[start:start + max(1, args.limit)]
    numbered = "\n".join(f"{start + i + 1:5d}  {line}" for i, line in enumerate(chunk))
    tail = "" if start + len(chunk) >= len(lines) else f"\n… ({len(lines) - start - len(chunk)} more lines)"
    return numbered + tail


@tool(name="write_file", description="Write text to a file inside the workspace (creates parent dirs).", capability="write")
async def write_file(ctx: ToolContext, args: WriteFileArgs) -> str:
    p = _resolve(ctx, args.path)
    if p is None:
        return f"error: path outside workspace: {args.path}"
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(args.content, encoding="utf-8")
    return f"wrote {len(args.content)} chars to {args.path}"


@tool(name="edit_file", description="Replace the first occurrence of `old` with `new` in a workspace file.", capability="write")
async def edit_file(ctx: ToolContext, args: EditFileArgs) -> str:
    p = _resolve(ctx, args.path)
    if p is None:
        return f"error: path outside workspace: {args.path}"
    if not p.exists():
        return f"error: file not found: {args.path}"
    text = p.read_text(encoding="utf-8", errors="replace")
    if args.old not in text:
        return f"error: old text not found in {args.path}"
    p.write_text(text.replace(args.old, args.new, 1), encoding="utf-8")
    return f"edited {args.path}"
