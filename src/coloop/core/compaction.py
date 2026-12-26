"""Checkpoint compaction: summarize old turns, keep the raw transcript untouched.

The model view becomes: system prompt (+ checkpoint summary) + messages after the checkpoint.
Cut points always land on a user message so an assistant ``tool_calls`` message is never
separated from its tool results.
"""
from __future__ import annotations

import json
from dataclasses import dataclass
from typing import Any

from coloop.core.context import estimate_messages_tokens
from coloop.llm.base import ChatRequest, TextDelta

SUMMARY_SYSTEM = """You compress a conversation between a user and an AI agent into a checkpoint summary.
The summary replaces the earlier turns, so it must preserve everything needed to continue the work.
Write in the same language the user writes in. Use exactly these sections (omit a section only if empty):

## 目标 (Goal)
## 已完成 (Done)
## 关键决定 (Key decisions)
## 文件与符号 (Files & symbols) — paths, functions, commands, exact values, names, numbers
## 待办 (Open tasks)
## 用户偏好 (User preferences)

Be specific: keep concrete facts (names, numbers, paths, answers given) verbatim. No preamble."""

TOOL_RESULT_CHARS = 1500
MAX_TRANSCRIPT_CHARS = 120_000


@dataclass(slots=True)
class Checkpoint:
    covered: int  # number of leading history messages replaced by ``summary``
    summary: str
    tokens_before: int = 0
    tokens_after: int = 0


def checkpoint_block(cp: Checkpoint | None) -> str:
    if cp is None or not cp.summary:
        return ""
    return (
        "# Conversation checkpoint\n"
        "Earlier turns of this session were compacted into the summary below. "
        "Treat it as reliable history.\n\n" + cp.summary.strip()
    )


def find_cut(history: list[dict[str, Any]], start: int, protect_last_n: int) -> int | None:
    """Largest index ``i`` in ``(start, len - keep]`` where ``history[i]`` is a user message.

    ``keep`` is ``protect_last_n`` but never more than half of the uncovered messages, so a
    manual /compact on a short session still has something to fold.
    """
    n = len(history)
    uncovered = n - start
    if uncovered < 2:
        return None
    keep = max(1, min(protect_last_n, uncovered // 2))
    for i in range(n - keep, start, -1):
        if history[i].get("role") == "user":
            return i
    return None


def render_transcript(messages: list[dict[str, Any]]) -> str:
    lines: list[str] = []
    for m in messages:
        role = m.get("role", "?")
        content = m.get("content")
        if isinstance(content, list):
            content = " ".join(str(b.get("text", "")) for b in content if isinstance(b, dict))
        content = content or ""
        if role == "tool":
            if len(content) > TOOL_RESULT_CHARS:
                content = content[:TOOL_RESULT_CHARS] + " …[truncated]"
            lines.append(f"[tool result] {content}")
            continue
        if content:
            lines.append(f"[{role}] {content}")
        for tc in m.get("tool_calls") or []:
            fn = tc.get("function") or {}
            args = fn.get("arguments", "")
            if not isinstance(args, str):
                args = json.dumps(args, ensure_ascii=False)
            lines.append(f"[{role} → tool {fn.get('name', '')}] {args[:500]}")
    text = "\n".join(lines)
    if len(text) > MAX_TRANSCRIPT_CHARS:  # keep the most recent part
        text = "…[earlier part truncated]\n" + text[-MAX_TRANSCRIPT_CHARS:]
    return text


def summary_budget(window: int | None) -> int:
    """Target summary size: ~1/8 of the window, between 200 and 2000 tokens."""
    if not window:
        return 2000
    return max(200, min(2000, window // 8))


class CheckpointCompactor:
    def __init__(self, protect_last_n: int = 20):
        self.protect_last_n = protect_last_n

    async def compact(
        self,
        router: Any,
        model: str,
        history: list[dict[str, Any]],
        previous: Checkpoint | None = None,
        guidance: str | None = None,
        protect_last_n: int | None = None,
        window: int | None = None,
    ) -> Checkpoint | None:
        start = previous.covered if previous else 0
        cut = find_cut(history, start, self.protect_last_n if protect_last_n is None else protect_last_n)
        if cut is None:
            return None
        before = estimate_messages_tokens(history[start:]) + (
            estimate_messages_tokens([{"content": previous.summary}]) if previous else 0
        )

        parts: list[str] = []
        if previous and previous.summary:
            parts.append("Previous checkpoint summary (merge it into the new one):\n" + previous.summary)
        parts.append("Conversation turns to compress:\n" + render_transcript(history[start:cut]))
        budget = summary_budget(window)
        parts.append(
            f"Length limit: the whole summary must stay under about {budget} tokens "
            f"(≈{budget} 汉字 or {budget * 3 // 4} English words). Prefer terse bullet points; keep exact facts."
        )
        if guidance:
            parts.append(f"Extra instruction from the user for this summary: {guidance}")
        req = ChatRequest(
            model=model,
            messages=[
                {"role": "system", "content": SUMMARY_SYSTEM},
                {"role": "user", "content": "\n\n".join(parts)},
            ],
            tools=None,
            # no output cap: reasoning models spend part of it thinking and an early cut-off
            # returns an empty summary; the length is controlled by the prompt instead
            max_tokens=None,
        )
        chunks: list[str] = []
        async for ev in router.stream(req):
            if isinstance(ev, TextDelta):
                chunks.append(ev.text)
        summary = "".join(chunks).strip()
        if not summary:
            return None
        after = estimate_messages_tokens([{"content": summary}]) + estimate_messages_tokens(history[cut:])
        if after >= before:  # a summary that doesn't shrink the context is useless
            return None
        return Checkpoint(covered=cut, summary=summary, tokens_before=before, tokens_after=after)
