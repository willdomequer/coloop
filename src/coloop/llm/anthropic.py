"""Anthropic Messages API adapter (``POST /v1/messages``, streaming SSE).

Internal messages use the OpenAI chat format; this adapter converts both ways:
system → top-level ``system`` (with a cache breakpoint), assistant ``tool_calls`` →
``tool_use`` blocks, ``tool`` messages → ``tool_result`` blocks in a user turn.
"""
from __future__ import annotations

import json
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

API_VERSION = "2023-06-01"
DEFAULT_MAX_TOKENS = 8192
_STOP_MAP = {"end_turn": "stop", "tool_use": "tool_calls", "max_tokens": "length", "stop_sequence": "stop"}


def _text_of(content: Any) -> str:
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        return "".join(str(b.get("text", "")) for b in content if isinstance(b, dict))
    return ""


def convert_tools(tools: list[dict[str, Any]] | None) -> list[dict[str, Any]] | None:
    if not tools:
        return None
    out = []
    for t in tools:
        fn = t.get("function", t)
        out.append({
            "name": fn["name"],
            "description": fn.get("description", ""),
            "input_schema": fn.get("parameters") or {"type": "object", "properties": {}},
        })
    return out


def convert_messages(messages: list[dict[str, Any]]) -> tuple[str, list[dict[str, Any]]]:
    """OpenAI-format messages → (system text, Anthropic messages with strictly alternating roles)."""
    system_parts: list[str] = []
    out: list[dict[str, Any]] = []

    def push(role: str, blocks: list[dict[str, Any]]) -> None:
        if not blocks:
            return
        if out and out[-1]["role"] == role:  # merge consecutive same-role turns
            out[-1]["content"].extend(blocks)
        else:
            out.append({"role": role, "content": list(blocks)})

    for m in messages:
        role = m.get("role")
        if role == "system":
            text = _text_of(m.get("content"))
            if text:
                system_parts.append(text)
        elif role == "user":
            text = _text_of(m.get("content"))
            push("user", [{"type": "text", "text": text or "(empty)"}])
        elif role == "assistant":
            blocks: list[dict[str, Any]] = []
            text = _text_of(m.get("content"))
            if text:
                blocks.append({"type": "text", "text": text})
            for tc in m.get("tool_calls") or []:
                fn = tc.get("function") or {}
                args = fn.get("arguments") or "{}"
                try:
                    parsed = json.loads(args) if isinstance(args, str) else dict(args)
                except (json.JSONDecodeError, TypeError, ValueError):
                    parsed = {"_raw": args}
                blocks.append({"type": "tool_use", "id": tc.get("id", ""), "name": fn.get("name", ""), "input": parsed})
            push("assistant", blocks or [{"type": "text", "text": "(empty)"}])
        elif role == "tool":
            push("user", [{
                "type": "tool_result",
                "tool_use_id": m.get("tool_call_id", ""),
                "content": _text_of(m.get("content")) or "(no output)",
            }])
    if out and out[0]["role"] != "user":  # the API requires a leading user turn
        out.insert(0, {"role": "user", "content": [{"type": "text", "text": "(continue)"}]})
    return "\n\n".join(system_parts), out


class AnthropicProvider(Provider):
    def __init__(
        self,
        api_key: str | None,
        base_url: str = "https://api.anthropic.com",
        client: httpx.AsyncClient | None = None,
        timeout: float = 120.0,
    ):
        self.api_key = api_key
        self.base_url = base_url.rstrip("/").removesuffix("/v1")
        self._client = client
        self._owns_client = client is None
        self.timeout = timeout

    async def _get_client(self) -> httpx.AsyncClient:
        if self._client is None:
            self._client = httpx.AsyncClient(timeout=httpx.Timeout(self.timeout, connect=15.0))
        return self._client

    async def aclose(self) -> None:
        if self._owns_client and self._client is not None:
            await self._client.aclose()
            self._client = None

    def _headers(self) -> dict[str, str]:
        h = {"content-type": "application/json", "anthropic-version": API_VERSION}
        if self.api_key:
            h["x-api-key"] = self.api_key
        return h

    def _body(self, req: ChatRequest) -> dict[str, Any]:
        msgs = req.messages
        if req.system:
            msgs = [{"role": "system", "content": req.system}, *msgs]
        system, messages = convert_messages(msgs)
        body: dict[str, Any] = {
            "model": req.model,
            "messages": messages,
            "max_tokens": req.max_tokens or DEFAULT_MAX_TOKENS,
            "stream": True,
        }
        if system:
            # cache breakpoint on the (stable-first) system prompt
            body["system"] = [{"type": "text", "text": system, "cache_control": {"type": "ephemeral"}}]
        tools = convert_tools(req.tools)
        if tools:
            body["tools"] = tools
            body["tool_choice"] = {"auto": {"type": "auto"}, "required": {"type": "any"},
                                   "none": {"type": "none"}}[req.tool_choice]
        if req.temperature is not None:
            body["temperature"] = req.temperature
        return body

    @staticmethod
    def _raise_for_status(status: int, raw: bytes | str) -> None:
        text = (raw.decode("utf-8", errors="replace") if isinstance(raw, bytes) else raw)[:500]
        if status in (401, 403):
            raise AuthError(f"authentication failed ({status}): {text}")
        low = text.lower()
        if status in (400, 413) and ("prompt is too long" in low or "context" in low or "too many tokens" in low):
            raise ContextOverflowError(text)
        raise RetryableError(f"provider error ({status}): {text}", status_code=status)

    async def list_models(self, timeout: float = 10.0) -> list[dict[str, Any]]:
        client = await self._get_client()
        try:
            resp = await client.get(f"{self.base_url}/v1/models", headers=self._headers(), timeout=timeout)
        except httpx.TransportError as exc:
            raise RetryableError(f"provider connection error: {exc}") from exc
        if resp.status_code >= 400:
            self._raise_for_status(resp.status_code, resp.text)
        items = resp.json().get("data") or []
        return [{"id": i.get("id"), "description": i.get("display_name", "")} for i in items if isinstance(i, dict)]

    async def stream(self, req: ChatRequest) -> AsyncIterator[LLMEvent]:
        client = await self._get_client()
        blocks: dict[int, dict[str, Any]] = {}
        stop = "stop"
        input_tokens = cache_read = cache_write = 0
        try:
            async with client.stream("POST", f"{self.base_url}/v1/messages", headers=self._headers(),
                                     json=self._body(req)) as resp:
                if resp.status_code >= 400:
                    self._raise_for_status(resp.status_code, await resp.aread())
                async for line in resp.aiter_lines():
                    if not line.startswith("data:"):
                        continue
                    data = line[5:].strip()
                    if not data:
                        continue
                    try:
                        ev = json.loads(data)
                    except json.JSONDecodeError:
                        continue
                    kind = ev.get("type")
                    if kind == "message_start":
                        u = (ev.get("message") or {}).get("usage") or {}
                        cache_read = int(u.get("cache_read_input_tokens", 0) or 0)
                        cache_write = int(u.get("cache_creation_input_tokens", 0) or 0)
                        input_tokens = int(u.get("input_tokens", 0)) + cache_read + cache_write
                    elif kind == "content_block_start":
                        cb = ev.get("content_block") or {}
                        blocks[ev.get("index", 0)] = {"type": cb.get("type"), "id": cb.get("id"),
                                                      "name": cb.get("name"), "json": ""}
                    elif kind == "content_block_delta":
                        d = ev.get("delta") or {}
                        dt = d.get("type")
                        if dt == "text_delta" and d.get("text"):
                            yield TextDelta(d["text"])
                        elif dt == "thinking_delta" and d.get("thinking"):
                            yield ReasoningDelta(d["thinking"])
                        elif dt == "input_json_delta":
                            blocks.setdefault(ev.get("index", 0), {"type": "tool_use", "json": ""})
                            blocks[ev.get("index", 0)]["json"] += d.get("partial_json", "")
                    elif kind == "content_block_stop":
                        b = blocks.pop(ev.get("index", 0), None)
                        if b and b.get("type") == "tool_use":
                            try:
                                args = json.loads(b["json"]) if b["json"].strip() else {}
                            except json.JSONDecodeError:
                                args = {"_raw": b["json"]}
                            yield ToolCallFinished(id=b.get("id") or "", name=b.get("name") or "", arguments=args)
                    elif kind == "message_delta":
                        reason = (ev.get("delta") or {}).get("stop_reason")
                        if reason:
                            stop = _STOP_MAP.get(reason, reason)
                        out_tokens = int((ev.get("usage") or {}).get("output_tokens", 0))
                        yield Usage(input_tokens=input_tokens, output_tokens=out_tokens,
                                    cache_read_tokens=cache_read, cache_write_tokens=cache_write)
                        input_tokens = cache_read = cache_write = 0
                    elif kind == "error":
                        err = ev.get("error") or {}
                        msg = f"{err.get('type', 'error')}: {err.get('message', '')}"
                        if err.get("type") == "overloaded_error":
                            raise RetryableError(msg, status_code=529)
                        if "prompt is too long" in msg.lower():
                            raise ContextOverflowError(msg)
                        raise RetryableError(msg)
        except httpx.TimeoutException as exc:
            raise RetryableError(f"provider timeout: {exc}") from exc
        except httpx.TransportError as exc:
            raise RetryableError(f"provider connection error: {exc}") from exc
        yield StreamEnd(stop)
