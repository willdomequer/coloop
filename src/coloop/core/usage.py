"""Process-level usage accounting: API time, per-model tokens, and code changes."""
from __future__ import annotations

import time
from collections.abc import AsyncIterator
from dataclasses import dataclass, field
from typing import Any

from coloop.llm.base import ChatRequest, LLMEvent, Usage


@dataclass
class ModelUsage:
    input_tokens: int = 0
    output_tokens: int = 0
    cache_read_tokens: int = 0
    cache_write_tokens: int = 0
    requests: int = 0


@dataclass
class UsageMeter:
    api_seconds: float = 0.0
    by_model: dict[str, ModelUsage] = field(default_factory=dict)
    lines_added: int = 0
    lines_removed: int = 0

    def add_usage(self, spec: str, u: Usage) -> None:
        m = self.by_model.setdefault(spec, ModelUsage())
        m.input_tokens += u.input_tokens
        m.output_tokens += u.output_tokens
        m.cache_read_tokens += u.cache_read_tokens
        m.cache_write_tokens += u.cache_write_tokens

    def add_code_changes(self, added: int, removed: int) -> None:
        self.lines_added += added
        self.lines_removed += removed


class MeteredRouter:
    """Wraps whatever router the loop currently uses (``/model`` swaps it) and meters every call.

    Tokens are attributed to the model that actually served the request (fallbacks included);
    time is wall-clock spent waiting on the provider stream.
    """

    def __init__(self, get_router: Any, meter: UsageMeter):
        self._get_router = get_router
        self.meter = meter

    async def stream(self, req: ChatRequest) -> AsyncIterator[LLMEvent]:
        router = self._get_router()
        if hasattr(router, "last_used"):
            router.last_used = None  # so a failed call isn't attributed to an earlier model
        usages: list[Usage] = []
        started = time.monotonic()
        try:
            async for ev in router.stream(req):
                if isinstance(ev, Usage):
                    usages.append(ev)
                yield ev
        finally:
            self.meter.api_seconds += time.monotonic() - started
            spec = getattr(router, "last_used", None) or router.primary[0]
            self.meter.by_model.setdefault(spec, ModelUsage()).requests += 1
            for u in usages:
                self.meter.add_usage(spec, u)
