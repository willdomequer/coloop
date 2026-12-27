"""ApprovalService: applies the permission policy and asks a human when the verdict is ASK.

- hardline / read-only denials are returned to the model with a clear reason
- "allow for this session" remembers ``tool:rule`` so similar commands are not asked again
- denial breaker: after N consecutive human denials the model is told to stop and explain
- every non-trivial decision goes to the audit ledger (no command content stored)
"""
from __future__ import annotations

import asyncio
import uuid
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from typing import Any

from coloop.security.policy import Decision, Verdict, command_of, decide
from coloop.tools.base import ToolContext, ToolSpec

ALLOW_ONCE = "allow_once"
ALLOW_SESSION = "allow_session"
DENY = "deny"
TIMEOUT = "timeout"
DENIAL_BREAKER = 3


@dataclass
class ApprovalRequest:
    id: str
    run_id: str
    session_id: str
    call_id: str
    tool: str
    rule: str
    reason: str
    command: str | None = None
    summary: str = ""
    options: tuple[str, ...] = (ALLOW_ONCE, ALLOW_SESSION, DENY)


ApprovalHandler = Callable[[ApprovalRequest], Awaitable[str]]


@dataclass
class ApprovalOutcome:
    allowed: bool
    message: str = ""
    decision: Decision | None = None
    answer: str | None = None


@dataclass
class _SessionState:
    allowed_keys: set[str] = field(default_factory=set)
    consecutive_denials: int = 0


class ApprovalService:
    def __init__(
        self,
        handler: ApprovalHandler | None = None,
        timeout_s: float = 300.0,
        allow: list[str] | None = None,
        store: Any = None,
    ):
        self.handler = handler
        self.timeout_s = timeout_s
        self.allow = list(allow or [])
        self.store = store
        self._sessions: dict[str, _SessionState] = {}
        self._locks: dict[str, asyncio.Lock] = {}  # one prompt per session at a time

    def _state(self, session_id: str) -> _SessionState:
        return self._sessions.setdefault(session_id, _SessionState())

    def reset_session(self, session_id: str) -> None:
        self._sessions.pop(session_id, None)

    def session_allowances(self, session_id: str) -> list[str]:
        return sorted(self._state(session_id).allowed_keys)

    def _audit(self, kind: str, ctx: ToolContext, spec: ToolSpec, verdict: str, d: Decision) -> None:
        if self.store is not None:
            self.store.audit(kind, session_id=ctx.session_id, run_id=ctx.run_id, tool=spec.name,
                             verdict=verdict, rule=d.rule, detail=d.reason)

    async def authorize(self, spec: ToolSpec, args: dict[str, Any], ctx: ToolContext, call_id: str = "") -> ApprovalOutcome:
        d = decide(spec, args, ctx.permission_mode, ctx.workspace, self.allow)
        if d.verdict == Verdict.ALLOW:
            return ApprovalOutcome(True, decision=d)
        if d.verdict == Verdict.DENY:
            self._audit("policy_deny", ctx, spec, "deny", d)
            if d.rule == "read_only":
                msg = f"denied by permission mode (read_only): {d.reason}. Tell the user this needs a different permission mode."
            else:
                msg = (f"blocked by safety policy — {d.reason}. This operation is never allowed; "
                       "do not try to work around it. Explain to the user instead.")
            return ApprovalOutcome(False, msg, d)

        state = self._state(ctx.session_id)
        key = f"{spec.name}:{d.rule}"
        if key in state.allowed_keys:
            self._audit("approval", ctx, spec, "allow_session_cached", d)
            return ApprovalOutcome(True, decision=d, answer=ALLOW_SESSION)

        req = ApprovalRequest(
            id=uuid.uuid4().hex[:12], run_id=ctx.run_id, session_id=ctx.session_id, call_id=call_id,
            tool=spec.name, rule=d.rule, reason=d.reason, command=command_of(spec, args),
            summary=command_of(spec, args) or ", ".join(f"{k}={v!r}"[:80] for k, v in args.items()),
        )
        if self.handler is None:
            answer = "non_interactive"
        else:
            async with self._locks.setdefault(ctx.session_id, asyncio.Lock()):
                try:
                    answer = await asyncio.wait_for(self.handler(req), timeout=self.timeout_s)
                except TimeoutError:
                    answer = TIMEOUT
        self._audit("approval", ctx, spec, answer, d)

        if answer in (ALLOW_ONCE, ALLOW_SESSION):
            state.consecutive_denials = 0
            if answer == ALLOW_SESSION:
                state.allowed_keys.add(key)
            return ApprovalOutcome(True, decision=d, answer=answer)

        state.consecutive_denials += 1
        if answer == "non_interactive":
            msg = (f"needs human approval ({d.reason}) but no one can approve in non-interactive mode. "
                   "Do not retry; tell the user to rerun with --yes or a different permission mode if intended.")
        elif answer == TIMEOUT:
            msg = f"approval timed out ({d.reason}); treated as denied. Do not retry the same operation."
        else:
            msg = (f"denied by the user ({d.reason}). Don't retry it for this request; choose a safer "
                   "approach or ask the user how to proceed. If the user later explicitly asks for it again, "
                   "you may call it again — they will be asked to approve it again.")
        if state.consecutive_denials >= DENIAL_BREAKER:
            msg += (f" The user has now denied {state.consecutive_denials} operations in a row: STOP attempting "
                    "risky operations, explain what you were trying to do and why, and wait for instructions.")
        return ApprovalOutcome(False, msg, d, answer)
