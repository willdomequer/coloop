"""Run events emitted by the agent loop and consumed by CLI / Gateway / channels."""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Literal


@dataclass(slots=True)
class RunStarted:
    run_id: str
    session_id: str

    @property
    def kind(self) -> str:
        return "run_started"


@dataclass(slots=True)
class MessageDelta:
    run_id: str
    text: str

    @property
    def kind(self) -> str:
        return "message_delta"


@dataclass(slots=True)
class ReasoningDelta:
    run_id: str
    text: str

    @property
    def kind(self) -> str:
        return "reasoning_delta"


@dataclass(slots=True)
class ToolStarted:
    run_id: str
    call_id: str
    name: str
    args_summary: str = ""

    @property
    def kind(self) -> str:
        return "tool_started"


@dataclass(slots=True)
class ToolFinished:
    run_id: str
    call_id: str
    ok: bool
    result_preview: str = ""
    duration_ms: int = 0

    @property
    def kind(self) -> str:
        return "tool_finished"


@dataclass(slots=True)
class ApprovalRequested:
    run_id: str
    call_id: str
    summary: str
    options: tuple[str, ...] = ("allow_once", "allow_session", "deny")

    @property
    def kind(self) -> str:
        return "approval_requested"


@dataclass(slots=True)
class ContextCompacted:
    run_id: str
    before_tokens: int
    after_tokens: int

    @property
    def kind(self) -> str:
        return "context_compacted"


@dataclass(slots=True)
class SteerApplied:
    """A message sent while the run was active was injected at a safe point (gateway ``steer`` mode)."""

    run_id: str
    text: str

    @property
    def kind(self) -> str:
        return "steer_applied"


@dataclass(slots=True)
class SubagentEvent:
    """An event from a delegated child run, re-emitted by the parent run while its tool is executing."""

    run_id: str  # parent run
    event: Any  # the child's RunEvent
    meta: dict[str, Any] = field(default_factory=dict)  # parent_run_id, depth, task_index, task, session_id

    @property
    def kind(self) -> str:
        return "subagent_event"


@dataclass(slots=True)
class RunFinished:
    run_id: str
    text: str
    usage: dict[str, Any] = field(default_factory=dict)

    @property
    def kind(self) -> str:
        return "run_finished"


@dataclass(slots=True)
class RunFailed:
    run_id: str
    error: str
    retryable: bool = False

    @property
    def kind(self) -> str:
        return "run_failed"


@dataclass(slots=True)
class RunAborted:
    run_id: str
    reason: str = "aborted"

    @property
    def kind(self) -> str:
        return "run_aborted"


RunEvent = (
    RunStarted
    | MessageDelta
    | ReasoningDelta
    | ToolStarted
    | ToolFinished
    | ApprovalRequested
    | ContextCompacted
    | SteerApplied
    | SubagentEvent
    | RunFinished
    | RunFailed
    | RunAborted
)

EventKind = Literal[
    "run_started",
    "message_delta",
    "reasoning_delta",
    "tool_started",
    "tool_finished",
    "approval_requested",
    "context_compacted",
    "run_finished",
    "run_failed",
    "run_aborted",
]
