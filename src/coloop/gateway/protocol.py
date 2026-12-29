"""Gateway wire protocol (v1): JSON text frames ``req`` / ``res`` / ``event``.

Single source of truth for frame shapes; ``frontend/src/api/protocol.ts`` mirrors it and
``tests/test_gateway_protocol.py`` snapshots the field names so the two can't drift silently.
"""
from __future__ import annotations

from typing import Any, Literal

from pydantic import BaseModel, Field

from coloop.core.events import (
    ContextCompacted,
    MessageDelta,
    ReasoningDelta,
    RunAborted,
    RunFailed,
    RunFinished,
    RunStarted,
    SteerApplied,
    SubagentEvent,
    ToolFinished,
    ToolStarted,
)

PROTOCOL_VERSION = 1
SERVER_NAME = "coloop"

QUEUE_MODES = ("followup", "steer", "collect", "interrupt")
QueueMode = Literal["followup", "steer", "collect", "interrupt"]

METHODS = (
    "connect", "health", "status",
    "chat.send", "chat.abort", "chat.history", "chat.flush",
    "sessions.list", "sessions.create", "sessions.subscribe", "sessions.reset", "sessions.delete",
    "sessions.compact",
    "agent.wait",
    "approval.respond", "approval.list_pending", "clarify.respond",
    "config.get", "config.set", "models.list",
    "skills.list", "skills.view", "memory.list", "memory.search",
    "cron.list", "cron.add", "cron.remove", "cron.toggle", "cron.run", "cron.logs",
    "plugins.list", "channels.list", "channels.pair",
)

EVENTS = ("agent", "approval", "clarify", "compaction", "session", "presence", "gateway", "cron")


class ReqFrame(BaseModel):
    type: Literal["req"]
    id: str
    method: str
    params: dict[str, Any] = Field(default_factory=dict)


class ProtocolError(Exception):
    """Raised by method handlers; becomes ``{"ok": false, "error": {code, message}}``."""

    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


def res_ok(req_id: str, payload: Any = None) -> dict[str, Any]:
    return {"type": "res", "id": req_id, "ok": True, "payload": payload if payload is not None else {}}


def res_err(req_id: str, code: str, message: str) -> dict[str, Any]:
    return {"type": "res", "id": req_id, "ok": False, "error": {"code": code, "message": message}}


def event_frame(event: str, payload: dict[str, Any], seq: int) -> dict[str, Any]:
    return {"type": "event", "event": event, "seq": seq, "payload": payload}


def agent_payload(ev: Any, session_key: str) -> tuple[str, dict[str, Any]]:
    """Map a RunEvent to ``(event_name, payload)``."""
    base: dict[str, Any] = {"runId": ev.run_id, "sessionKey": session_key}
    if isinstance(ev, SubagentEvent):
        _, child = agent_payload(ev.event, session_key)
        child.pop("sessionKey", None)
        return "agent", {**base, "stream": "subagent", "depth": ev.meta.get("depth", 1),
                         "taskIndex": ev.meta.get("task_index", 0), "task": ev.meta.get("task", ""),
                         "childSession": ev.meta.get("session_id", ""), "child": child}
    if isinstance(ev, RunStarted):
        return "agent", {**base, "stream": "lifecycle", "phase": "start"}
    if isinstance(ev, MessageDelta):
        return "agent", {**base, "stream": "assistant", "delta": ev.text}
    if isinstance(ev, ReasoningDelta):
        return "agent", {**base, "stream": "reasoning", "delta": ev.text}
    if isinstance(ev, ToolStarted):
        return "agent", {**base, "stream": "tool", "phase": "start", "callId": ev.call_id, "name": ev.name,
                         "args": ev.args_summary}
    if isinstance(ev, ToolFinished):
        return "agent", {**base, "stream": "tool", "phase": "end", "callId": ev.call_id, "ok": ev.ok,
                         "preview": ev.result_preview, "durationMs": ev.duration_ms}
    if isinstance(ev, SteerApplied):
        return "agent", {**base, "stream": "steer", "text": ev.text}
    if isinstance(ev, ContextCompacted):
        return "compaction", {**base, "beforeTokens": ev.before_tokens, "afterTokens": ev.after_tokens}
    if isinstance(ev, RunFinished):
        return "agent", {**base, "stream": "lifecycle", "phase": "end", "text": ev.text, "usage": ev.usage}
    if isinstance(ev, RunFailed):
        return "agent", {**base, "stream": "lifecycle", "phase": "error", "error": ev.error,
                         "retryable": ev.retryable}
    if isinstance(ev, RunAborted):
        return "agent", {**base, "stream": "lifecycle", "phase": "aborted", "reason": ev.reason}
    return "agent", {**base, "stream": "unknown", "kind": getattr(ev, "kind", "?")}


def history_items(messages: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """Transcript → UI items: user / assistant text, and tool calls merged with their results."""
    items: list[dict[str, Any]] = []
    calls: dict[str, dict[str, Any]] = {}
    for m in messages:
        role = m.get("role")
        if role == "user":
            items.append({"role": "user", "text": str(m.get("content") or "")})
        elif role == "assistant":
            if m.get("content"):
                items.append({"role": "assistant", "text": str(m["content"])})
            for tc in m.get("tool_calls") or []:
                fn = tc.get("function") or {}
                item = {"role": "tool", "callId": tc.get("id", ""), "name": fn.get("name", ""),
                        "args": str(fn.get("arguments") or "")[:200], "ok": None, "preview": ""}
                calls[item["callId"]] = item
                items.append(item)
        elif role == "tool":
            item = calls.get(str(m.get("tool_call_id") or ""))
            if item is not None:
                content = str(m.get("content") or "")
                item["preview"] = content[:300]
                item["ok"] = not content.startswith(("error", "denied", "blocked", "aborted"))
    return items
