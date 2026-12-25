"""Model router: primary + fallback chain, retry with backoff."""
from __future__ import annotations

import asyncio
from collections.abc import AsyncIterator

from coloop.core.errors import AuthError, ContextOverflowError, RetryableError
from coloop.llm.base import ChatRequest, LLMEvent, Provider


def parse_model_spec(spec: str) -> tuple[str | None, str]:
    """``"openai:gpt-4o"`` → ``("openai", "gpt-4o")``; ``"gpt-4o"`` → ``(None, "gpt-4o")``."""
    if ":" in spec:
        provider, model = spec.split(":", 1)
        return provider or None, model
    return None, spec


class ModelRouter:
    """Tries the primary provider, retries transient errors, then walks the fallback chain."""

    def __init__(
        self,
        primary: tuple[str, Provider],
        fallback: list[tuple[str, Provider]] | None = None,
        max_retries: int = 2,
        backoff_base: float = 0.5,
    ):
        self.primary = primary
        self.fallback = list(fallback or [])
        self.max_retries = max_retries
        self.backoff_base = backoff_base
        self.last_used: str | None = None

    def _chain(self) -> list[tuple[str, Provider]]:
        return [self.primary, *self.fallback]

    async def stream(self, req: ChatRequest) -> AsyncIterator[LLMEvent]:
        last_exc: BaseException | None = None
        for spec, provider in self._chain():
            attempt = 0
            while True:
                sent = False
                try:
                    async for ev in provider.stream(req):
                        sent = True
                        yield ev
                    self.last_used = spec
                    return
                except RetryableError as exc:
                    last_exc = exc
                    if sent or attempt >= self.max_retries:
                        break  # don't retry mid-stream; move to next provider
                    attempt += 1
                    if self.backoff_base > 0:
                        await asyncio.sleep(self.backoff_base * (2 ** (attempt - 1)))
                except (AuthError, ContextOverflowError):
                    raise
        if last_exc is not None:
            raise last_exc
        raise RetryableError("no provider available")
