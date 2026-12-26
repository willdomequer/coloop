"""Provider-neutral LLM types and the scriptable FakeProvider."""
from __future__ import annotations

from collections.abc import AsyncIterator
from dataclasses import dataclass, field
from typing import Any, Literal


@dataclass(slots=True)
class TextDelta:
    text: str


@dataclass(slots=True)
class ReasoningDelta:
    text: str


@dataclass(slots=True)
class ToolCallFinished:
    id: str
    name: str
    arguments: dict[str, Any] = field(default_factory=dict)


@dataclass(slots=True)
class Usage:
    input_tokens: int = 0  # whole prompt, including cached parts
    output_tokens: int = 0
    cache_read_tokens: int = 0
    cache_write_tokens: int = 0


@dataclass(slots=True)
class StreamEnd:
    stop_reason: str = "stop"


LLMEvent = TextDelta | ReasoningDelta | ToolCallFinished | Usage | StreamEnd


@dataclass
class ChatRequest:
    model: str
    messages: list[dict[str, Any]]
    tools: list[dict[str, Any]] | None = None
    temperature: float | None = None
    max_tokens: int | None = None
    system: str | None = None
    tool_choice: Literal["auto", "none", "required"] = "auto"


class ProviderError(Exception):
    """Raised by FakeProvider or adapters when a request cannot be served."""


class Provider:
    """Provider protocol: implement ``stream`` returning an async iterator of LLMEvents."""

    async def stream(self, req: ChatRequest) -> AsyncIterator[LLMEvent]:  # pragma: no cover - protocol
        raise NotImplementedError
        yield  # type: ignore[unreachable]

    async def list_models(self, timeout: float = 10.0) -> list[dict[str, Any]]:
        return []

    async def aclose(self) -> None:
        return None


class FakeProvider(Provider):
    """Deterministic scripted provider used by tests and offline evals.

    ``script`` is a list of steps; each step is a list of items: a string becomes a
    ``TextDelta``, an ``LLMEvent`` is yielded as-is. ``StreamEnd`` is appended
    automatically unless the step already yields one.
    """

    def __init__(self, script: list[list[Any]] | None = None):
        self.script: list[list[Any]] = list(script or [])
        self.calls: list[ChatRequest] = []

    async def stream(self, req: ChatRequest) -> AsyncIterator[LLMEvent]:
        self.calls.append(req)
        if not self.script:
            raise ProviderError("FakeProvider script exhausted")
        step = self.script.pop(0)
        saw_end = False
        for item in step:
            if isinstance(item, str):
                yield TextDelta(item)
            elif isinstance(item, StreamEnd):
                saw_end = True
                yield item
            else:
                yield item
        if not saw_end:
            yield StreamEnd("stop")
