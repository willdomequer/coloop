"""Ollama adapter: chat via its OpenAI-compatible ``/v1`` endpoint, model discovery via ``/api/tags``."""
from __future__ import annotations

from typing import Any

import httpx

from coloop.core.errors import RetryableError
from coloop.llm.openai_compat import OpenAICompatProvider

DEFAULT_BASE_URL = "http://localhost:11434/v1"


class OllamaProvider(OpenAICompatProvider):
    def __init__(self, base_url: str = DEFAULT_BASE_URL, client: httpx.AsyncClient | None = None,
                 timeout: float = 300.0):
        base = base_url.rstrip("/")
        if not base.endswith("/v1"):
            base += "/v1"
        super().__init__(api_key=None, base_url=base, client=client, timeout=timeout, curl_fallback=False)

    @property
    def native_root(self) -> str:
        return self.base_url.removesuffix("/v1")

    async def list_models(self, timeout: float = 10.0) -> list[dict[str, Any]]:
        """Installed local models (``/api/tags``); falls back to ``/v1/models``."""
        client = await self._get_client()
        try:
            resp = await client.get(f"{self.native_root}/api/tags", timeout=timeout)
        except httpx.TransportError as exc:
            raise RetryableError(f"cannot reach Ollama at {self.native_root}: {exc}") from exc
        if resp.status_code >= 400:
            return await super().list_models(timeout)
        out = []
        for m in resp.json().get("models") or []:
            details = m.get("details") or {}
            desc = " ".join(x for x in (details.get("parameter_size"), details.get("quantization_level")) if x)
            out.append({"id": m.get("name") or m.get("model"), "description": desc})
        return out
