"""Context fitting: token estimation and oldest-first trimming."""
from __future__ import annotations

import json
from typing import Any

from coloop.llm.tokens import estimate_tokens


def estimate_message_tokens(msg: dict[str, Any]) -> int:
    content = msg.get("content")
    if isinstance(content, str):
        total = estimate_tokens(content)
    elif isinstance(content, list):
        total = sum(estimate_tokens(json.dumps(part, ensure_ascii=False, default=str)) for part in content)
    else:
        total = 0
    for tc in msg.get("tool_calls") or []:
        total += estimate_tokens(json.dumps(tc, ensure_ascii=False, default=str))
    return total + 4


def estimate_messages_tokens(messages: list[dict[str, Any]]) -> int:
    return sum(estimate_message_tokens(m) for m in messages)


def fit_messages(messages: list[dict[str, Any]], window: int, reserve: int = 2048) -> list[dict[str, Any]]:
    """Drop oldest non-system messages until the estimate fits ``window - reserve``.

    Always keeps the most recent message. Tool messages are dropped together with
    their preceding assistant ``tool_calls`` message when possible.
    """
    budget = max(256, window - reserve)
    if estimate_messages_tokens(messages) <= budget:
        return list(messages)

    head = [m for m in messages if m.get("role") == "system"]
    rest = [m for m in messages if m.get("role") != "system"]
    while len(rest) > 1 and estimate_messages_tokens(head + rest) > budget:
        rest.pop(0)
        # don't leave an orphan tool result at the front
        while len(rest) > 1 and rest[0].get("role") == "tool":
            rest.pop(0)
    return head + rest
