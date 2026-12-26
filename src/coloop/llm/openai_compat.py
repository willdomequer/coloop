"""OpenAI-compatible ``/chat/completions`` provider with streaming SSE parsing.

Uses ``httpx`` by default. Some internal gateways (e.g. Hunyuan's HK_API_BASE) fail
Python's TLS stack with ``SSL record layer failure`` while the system ``curl`` works,
so a transparent ``curl`` fallback is used for such transport errors.
"""
from __future__ import annotations

import asyncio
import json
import shutil
from collections.abc import AsyncIterator
from typing import Any

import httpx

from coloop.core.errors import AuthError, ContextOverflowError, RetryableError
from coloop.llm.base import (
    ChatRequest,
    LLMEvent,
    Provider,
    ReasoningDelta,
    StreamEnd,
    TextDelta,
    ToolCallFinished,
    Usage,
)

_HTTP_STATUS_MARK = "\n__COLOOP_HTTP_STATUS__"


class OpenAICompatProvider(Provider):
    """Works with OpenAI, OpenRouter, DeepSeek, vLLM, LM Studio, Ollama /v1, Hunyuan, etc."""

    @staticmethod
    def _endpoint(base_url: str) -> str:
        """Accept either a base URL (``.../v1``) or a full ``.../chat/completions`` URL."""
        base = base_url.rstrip("/")
        if base.endswith("/chat/completions"):
            return base
        return f"{base}/chat/completions"

    def __init__(
        self,
        api_key: str | None,
        base_url: str = "https://api.openai.com/v1",
        client: httpx.AsyncClient | None = None,
        timeout: float = 120.0,
        extra_headers: dict[str, str] | None = None,
        curl_fallback: bool = True,
    ):
        self.api_key = api_key
        self.base_url = base_url.rstrip("/")
        self._client = client
        self._owns_client = client is None
        self.timeout = timeout
        self.extra_headers = extra_headers or {}
        self.curl_fallback = curl_fallback

    async def _get_client(self) -> httpx.AsyncClient:
        if self._client is None:
            self._client = httpx.AsyncClient(timeout=httpx.Timeout(self.timeout, connect=15.0))
        return self._client

    async def aclose(self) -> None:
        if self._owns_client and self._client is not None:
            await self._client.aclose()
            self._client = None

    def _headers(self) -> dict[str, str]:
        h = {"content-type": "application/json", "accept": "text/event-stream"}
        if self.api_key:
            h["authorization"] = f"Bearer {self.api_key}"
        h.update(self.extra_headers)
        return h

    def _body(self, req: ChatRequest) -> dict[str, Any]:
        messages = list(req.messages)
        if req.system:
            messages = [{"role": "system", "content": req.system}, *messages]
        body: dict[str, Any] = {
            "model": req.model,
            "messages": messages,
            "stream": True,
            "stream_options": {"include_usage": True},
        }
        if req.tools:
            body["tools"] = req.tools
            body["tool_choice"] = req.tool_choice
        if req.temperature is not None:
            body["temperature"] = req.temperature
        if req.max_tokens is not None:
            body["max_tokens"] = req.max_tokens
        return body

    def _raise_for_status(self, status: int, raw: bytes | str) -> None:
        text = (raw.decode("utf-8", errors="replace") if isinstance(raw, bytes) else raw)[:500]
        if status in (401, 403):
            raise AuthError(f"authentication failed ({status}): {text}")
        if status == 400 and "context" in text.lower():
            raise ContextOverflowError(text)
        if status == 429 or status >= 500:
            raise RetryableError(f"provider error ({status}): {text}", status_code=status)
        raise RetryableError(f"provider error ({status}): {text}", status_code=status)

    # ------------------------------------------------------------------ models
    def _models_url(self) -> str:
        base = self.base_url.rstrip("/")
        base = base.removesuffix("/chat/completions")
        return f"{base}/models"

    async def list_models(self, timeout: float = 10.0) -> list[dict[str, Any]]:
        """GET ``/models``; returns the raw ``data`` entries (OpenAI list format)."""
        url = self._models_url()
        headers = {"accept": "application/json"}
        if self.api_key:
            headers["authorization"] = f"Bearer {self.api_key}"
        headers.update(self.extra_headers)
        try:
            client = await self._get_client()
            resp = await client.get(url, headers=headers, timeout=timeout)
            status, text = resp.status_code, resp.text
        except httpx.TransportError as exc:
            err = RetryableError(f"provider connection error: {exc}")
            if not (self._is_ssl_transport_error(err) and self.curl_fallback and shutil.which("curl")):
                raise err from exc
            status, text = await self._get_curl(url, headers, timeout)
        if status >= 400:
            self._raise_for_status(status, text)
        try:
            data = json.loads(text)
        except json.JSONDecodeError as exc:
            raise RetryableError(f"invalid /models response: {text[:200]}") from exc
        items = data.get("data") if isinstance(data, dict) else data
        return [i for i in (items or []) if isinstance(i, dict)]

    async def _get_curl(self, url: str, headers: dict[str, str], timeout: float) -> tuple[int, str]:
        args = ["curl", "-s", "--http1.1", "--max-time", str(int(max(1, timeout))), url]
        for k, v in headers.items():
            args += ["-H", f"{k}: {v}"]
        args += ["-w", _HTTP_STATUS_MARK + "%{http_code}"]
        proc = await asyncio.create_subprocess_exec(
            *args, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE
        )
        out, err = await proc.communicate()
        text = out.decode("utf-8", errors="replace")
        body, _, code = text.rpartition("__COLOOP_HTTP_STATUS__")
        body = body.rstrip("\n")
        if proc.returncode != 0 or not code.strip().isdigit():
            raise RetryableError(
                f"provider connection error (curl rc={proc.returncode}): "
                f"{err.decode('utf-8', errors='replace')[:200]}"
            )
        return int(code.strip()), body

    # ------------------------------------------------------------------ streaming
    async def stream(self, req: ChatRequest) -> AsyncIterator[LLMEvent]:
        url = self._endpoint(self.base_url)
        payload = self._body(req)
        try:
            async for ev in self._stream_httpx(url, payload):
                yield ev
        except RetryableError as exc:
            if self._is_ssl_transport_error(exc) and self.curl_fallback and shutil.which("curl"):
                async for ev in self._stream_curl(url, payload):
                    yield ev
            else:
                raise

    @staticmethod
    def _is_ssl_transport_error(exc: BaseException) -> bool:
        msg = str(exc).lower()
        return "ssl" in msg or "record layer" in msg or "wrong version number" in msg

    async def _stream_httpx(self, url: str, payload: dict[str, Any]) -> AsyncIterator[LLMEvent]:
        client = await self._get_client()
        tool_acc: dict[int, dict[str, Any]] = {}
        state = {"finish": None}
        try:
            async with client.stream("POST", url, headers=self._headers(), json=payload) as resp:
                if resp.status_code >= 400:
                    raw = await resp.aread()
                    self._raise_for_status(resp.status_code, raw)
                async for raw_line in resp.aiter_lines():
                    for ev in self._feed_line(raw_line, tool_acc, state):
                        yield ev
        except httpx.TimeoutException as exc:
            raise RetryableError(f"provider timeout: {exc}") from exc
        except httpx.TransportError as exc:
            raise RetryableError(f"provider connection error: {exc}") from exc
        for ev in self._finalize(tool_acc, state):
            yield ev

    async def _stream_curl(self, url: str, payload: dict[str, Any]) -> AsyncIterator[LLMEvent]:
        """Fallback transport: spawn ``curl`` and parse the SSE stream from stdout."""
        args = [
            "curl", "-sN", "--http1.1", "--max-time", str(int(self.timeout)),
            "-X", "POST", url,
            "-H", "content-type: application/json",
            "-H", "accept: text/event-stream",
        ]
        if self.api_key:
            args += ["-H", f"authorization: Bearer {self.api_key}"]
        for k, v in self.extra_headers.items():
            args += ["-H", f"{k}: {v}"]
        args += ["--data-binary", json.dumps(payload, ensure_ascii=False), "-w", _HTTP_STATUS_MARK + "%{http_code}"]

        proc = await asyncio.create_subprocess_exec(
            *args, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE
        )
        assert proc.stdout is not None
        tool_acc: dict[int, dict[str, Any]] = {}
        state: dict[str, Any] = {"finish": None}
        status_code = 0
        pending_marker = ""
        raw_tail: list[str] = []
        try:
            while True:
                line_b = await proc.stdout.readline()
                if not line_b:
                    break
                line = line_b.decode("utf-8", errors="replace").rstrip("\r\n")
                if _HTTP_STATUS_MARK.strip() in line or pending_marker:
                    # the -w output may share a line with the last body chunk
                    idx = line.find("__COLOOP_HTTP_STATUS__")
                    if idx >= 0:
                        before, _, after = line.partition("__COLOOP_HTTP_STATUS__")
                        if before.strip():
                            for ev in self._feed_line(before, tool_acc, state):
                                yield ev
                        if after.strip():
                            try:
                                status_code = int(after.strip())
                            except ValueError:
                                pending_marker = after
                        continue
                    if pending_marker:
                        pending_marker += line
                        try:
                            status_code = int(pending_marker.strip())
                            pending_marker = ""
                        except ValueError:
                            pass
                        continue
                if line and not line.startswith(("data:", ":", "{", "[")):
                    raw_tail.append(line)
                for ev in self._feed_line(line, tool_acc, state):
                    yield ev
        finally:
            err = b""
            if proc.stderr is not None:
                try:
                    err = await proc.stderr.read()
                except Exception:  # noqa: BLE001
                    err = b""
            rc = await proc.wait()
            if status_code == 0 and rc != 0 and not tool_acc:
                raise RetryableError(
                    f"provider connection error (curl rc={rc}): {err.decode('utf-8', errors='replace')[:200]}"
                )
        if status_code >= 400:
            self._raise_for_status(status_code, "\n".join(raw_tail)[:500] or f"HTTP {status_code}")
        for ev in self._finalize(tool_acc, state):
            yield ev

    # ------------------------------------------------------------------ parsing
    def _feed_line(self, raw_line: str, tool_acc: dict[int, dict[str, Any]], state: dict[str, Any]) -> list[LLMEvent]:
        line = raw_line.strip()
        if not line or line.startswith(":"):
            return []
        data = line[5:].strip() if line.startswith("data:") else line
        if data == "[DONE]":
            return []
        if not data.startswith("{"):
            return []
        try:
            chunk = json.loads(data)
        except json.JSONDecodeError:
            return []

        events: list[LLMEvent] = []
        usage = chunk.get("usage")
        if usage:
            events.append(
                Usage(
                    input_tokens=int(usage.get("prompt_tokens") or 0),
                    output_tokens=int(usage.get("completion_tokens") or 0),
                    cache_read_tokens=int((usage.get("prompt_tokens_details") or {}).get("cached_tokens") or 0),
                )
            )
        for choice in chunk.get("choices") or []:
            delta = choice.get("delta") or {}
            if choice.get("finish_reason"):
                state["finish"] = choice["finish_reason"]
            content = delta.get("content")
            if content:
                events.append(TextDelta(content))
            reasoning = delta.get("reasoning_content") or delta.get("reasoning")
            if reasoning:
                events.append(ReasoningDelta(reasoning))
            for tc in delta.get("tool_calls") or []:
                self._accumulate_tool_call(tool_acc, tc)
        return events

    def _finalize(self, tool_acc: dict[int, dict[str, Any]], state: dict[str, Any]) -> list[LLMEvent]:
        events: list[LLMEvent] = []
        for idx in sorted(tool_acc):
            item = tool_acc[idx]
            if not item.get("name"):
                continue
            events.append(
                ToolCallFinished(
                    id=item.get("id") or f"call_{idx}",
                    name=item["name"],
                    arguments=_parse_arguments(item.get("arguments", "")),
                )
            )
        events.append(StreamEnd(state.get("finish") or "stop"))
        return events

    @staticmethod
    def _accumulate_tool_call(acc: dict[int, dict[str, Any]], tc: dict[str, Any]) -> None:
        idx = int(tc.get("index", 0))
        slot = acc.setdefault(idx, {"id": None, "name": "", "arguments": ""})
        if tc.get("id"):
            slot["id"] = tc["id"]
        fn = tc.get("function") or {}
        if fn.get("name"):
            slot["name"] += fn["name"]
        if fn.get("arguments"):
            slot["arguments"] += fn["arguments"]


def _parse_arguments(raw: str) -> dict[str, Any]:
    if not raw or not raw.strip():
        return {}
    try:
        parsed = json.loads(raw)
    except json.JSONDecodeError:
        return {"__raw__": raw}
    return parsed if isinstance(parsed, dict) else {"__value__": parsed}
