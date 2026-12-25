"""AgentLoop: async event generator driving model ↔ tool turns."""
from __future__ import annotations

import asyncio
import json
import time
import uuid
from collections.abc import AsyncIterator
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from coloop.config import ColoopConfig
from coloop.core.budget import IterationBudget
from coloop.core.context import fit_messages
from coloop.core.errors import AbortedError, AuthError, ContextOverflowError, RetryableError
from coloop.core.events import (
    MessageDelta,
    ReasoningDelta,
    RunAborted,
    RunEvent,
    RunFailed,
    RunFinished,
    RunStarted,
    ToolFinished,
    ToolStarted,
)
from coloop.core.prompt import PromptBuilder
from coloop.llm.base import ChatRequest, StreamEnd, TextDelta, ToolCallFinished, Usage
from coloop.llm.router import ModelRouter
from coloop.llm.tokens import model_window
from coloop.tools.base import ToolContext
from coloop.tools.executor import ToolExecutor
from coloop.tools.registry import ToolRegistry

_EMPTY_REPLY_NUDGE = (
    "Your previous reply was empty. Based on the conversation and any tool results above, "
    "answer the user now. Do not repeat tool calls."
)


@dataclass
class RunContext:
    run_id: str
    session_id: str
    agent_id: str = "main"
    workspace: Path = field(default_factory=Path.cwd)
    permission_mode: str = "auto"
    max_turns: int | None = None
    model_override: str | None = None
    history: list[dict[str, Any]] = field(default_factory=list)
    recorder: Any = None  # optional: .append(session_id, message_dict)


class AgentLoop:
    def __init__(
        self,
        router: ModelRouter,
        registry: ToolRegistry,
        workspace: Path,
        prompt_builder: PromptBuilder | None = None,
        config: ColoopConfig | None = None,
        executor: ToolExecutor | None = None,
    ):
        self.router = router
        self.registry = registry
        self.workspace = workspace
        self.prompt_builder = prompt_builder or PromptBuilder(workspace=workspace)
        self.config = config or ColoopConfig()
        self.executor = executor or ToolExecutor(registry)

    # ------------------------------------------------------------------ helpers
    def _record(self, rc: RunContext, msg: dict[str, Any]) -> None:
        rc.history.append(msg)
        if rc.recorder is not None:
            rc.recorder.append(rc.session_id, msg)

    def _model(self, rc: RunContext) -> str:
        spec = rc.model_override or self.config.model.primary
        return spec.split(":", 1)[1] if ":" in spec else spec

    async def _stream_with_abort(self, req: ChatRequest, abort: asyncio.Event | None):
        agen = self.router.stream(req).__aiter__()
        while True:
            if abort is not None and abort.is_set():
                raise AbortedError("aborted")
            nxt = asyncio.ensure_future(agen.__anext__())
            if abort is None:
                try:
                    ev = await nxt
                except StopAsyncIteration:
                    return
                yield ev
                continue
            waiter = asyncio.ensure_future(abort.wait())
            done, _ = await asyncio.wait({nxt, waiter}, return_when=asyncio.FIRST_COMPLETED)
            if nxt not in done:
                nxt.cancel()
                waiter.cancel()
                raise AbortedError("aborted")
            waiter.cancel()
            try:
                ev = nxt.result()
            except StopAsyncIteration:
                return
            yield ev

    # ------------------------------------------------------------------ main
    async def run(
        self, rc: RunContext, user_input: str, abort: asyncio.Event | None = None
    ) -> AsyncIterator[RunEvent]:
        rid = rc.run_id or uuid.uuid4().hex
        rc.run_id = rid
        yield RunStarted(run_id=rid, session_id=rc.session_id)

        self._record(rc, {"role": "user", "content": user_input})

        max_turns = rc.max_turns if rc.max_turns is not None else self.config.agent.max_turns
        budget = IterationBudget(max_turns)
        turns = 0
        input_tokens = 0
        output_tokens = 0
        model = self._model(rc)
        window = model_window(model)

        while True:
            if budget.exhausted:
                yield RunFinished(
                    run_id=rid,
                    text=f"(iteration budget exhausted after {turns} turns; work may be incomplete)",
                    usage={"input_tokens": input_tokens, "output_tokens": output_tokens, "turns": turns},
                )
                return
            budget.consume()
            turns += 1

            # current model goes into the volatile tier so /model switches are visible to the model
            self.prompt_builder.model = rc.model_override or self.config.model.primary
            self.prompt_builder.session_id = rc.session_id
            system = self.prompt_builder.build().text
            messages = fit_messages(
                [{"role": "system", "content": system}, *rc.history], window=window
            )
            req = ChatRequest(
                model=model,
                messages=messages,
                tools=self.registry.schemas() or None,
                temperature=self.config.model.temperature,
                max_tokens=self.config.model.max_tokens,
            )

            text_parts: list[str] = []
            tool_calls: list[ToolCallFinished] = []
            try:
                async for ev in self._stream_with_abort(req, abort):
                    if isinstance(ev, TextDelta):
                        text_parts.append(ev.text)
                        yield MessageDelta(run_id=rid, text=ev.text)
                    elif isinstance(ev, ReasoningDelta):
                        yield ReasoningDelta(run_id=rid, text=ev.text)
                    elif isinstance(ev, ToolCallFinished):
                        tool_calls.append(ev)
                    elif isinstance(ev, Usage):
                        input_tokens += ev.input_tokens
                        output_tokens += ev.output_tokens
                    elif isinstance(ev, StreamEnd):
                        pass
            except AbortedError:
                yield RunAborted(run_id=rid, reason="aborted")
                return
            except AuthError as exc:
                yield RunFailed(run_id=rid, error=f"authentication error: {exc}", retryable=False)
                return
            except ContextOverflowError as exc:
                yield RunFailed(run_id=rid, error=f"context overflow: {exc}", retryable=False)
                return
            except RetryableError as exc:
                yield RunFailed(run_id=rid, error=f"provider error: {exc}", retryable=True)
                return
            except Exception as exc:  # noqa: BLE001
                yield RunFailed(run_id=rid, error=f"{type(exc).__name__}: {exc}", retryable=False)
                return

            text = "".join(text_parts)

            if tool_calls:
                assistant_msg: dict[str, Any] = {
                    "role": "assistant",
                    "content": text or None,
                    "tool_calls": [
                        {
                            "id": tc.id,
                            "type": "function",
                            "function": {"name": tc.name, "arguments": json.dumps(tc.arguments, ensure_ascii=False)},
                        }
                        for tc in tool_calls
                    ],
                }
                self._record(rc, assistant_msg)

                tctx = ToolContext(
                    run_id=rid,
                    session_id=rc.session_id,
                    agent_id=rc.agent_id,
                    workspace=rc.workspace,
                    permission_mode=rc.permission_mode,
                    abort=abort,
                )
                calls = [{"id": tc.id, "name": tc.name, "arguments": tc.arguments} for tc in tool_calls]
                for tc in tool_calls:
                    yield ToolStarted(
                        run_id=rid,
                        call_id=tc.id,
                        name=tc.name,
                        args_summary=json.dumps(tc.arguments, ensure_ascii=False, default=str)[:200],
                    )
                started = time.monotonic()
                results = await self.executor.run_batch(calls, tctx)
                elapsed_ms = int((time.monotonic() - started) * 1000)
                for tc, res in zip(tool_calls, results):
                    self._record(rc, {"role": "tool", "tool_call_id": tc.id, "content": res.content})
                    yield ToolFinished(
                        run_id=rid,
                        call_id=res.call_id,
                        ok=res.ok,
                        result_preview=res.content[:300],
                        duration_ms=res.duration_ms or elapsed_ms,
                    )
                continue

            if not text.strip():
                if turns < (budget.max_turns or 10**9) and not getattr(rc, "_nudged", False):
                    rc._nudged = True  # type: ignore[attr-defined]
                    self._record(rc, {"role": "user", "content": _EMPTY_REPLY_NUDGE})
                    continue
                yield RunFailed(run_id=rid, error="empty reply from model", retryable=False)
                return

            self._record(rc, {"role": "assistant", "content": text})
            yield RunFinished(
                run_id=rid,
                text=text,
                usage={"input_tokens": input_tokens, "output_tokens": output_tokens, "turns": turns},
            )
            return
