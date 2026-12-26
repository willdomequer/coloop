"""Anthropic and Ollama adapters (HTTP mocked)."""
from __future__ import annotations

import json

import httpx
import pytest

from coloop.core.errors import AuthError, ContextOverflowError, RetryableError
from coloop.llm.anthropic import AnthropicProvider, convert_messages, convert_tools
from coloop.llm.base import ChatRequest, StreamEnd, TextDelta, ToolCallFinished, Usage
from coloop.llm.ollama import OllamaProvider
from coloop.llm.providers import ProviderConfigError, make_provider


def test_convert_messages_roles_tools_and_merging():
    system, msgs = convert_messages([
        {"role": "system", "content": "sys A"},
        {"role": "user", "content": "list files"},
        {"role": "assistant", "content": "sure", "tool_calls": [
            {"id": "t1", "type": "function", "function": {"name": "exec", "arguments": '{"command": "ls"}'}},
            {"id": "t2", "type": "function", "function": {"name": "read_file", "arguments": '{"path": "a"}'}},
        ]},
        {"role": "tool", "tool_call_id": "t1", "content": "a.txt"},
        {"role": "tool", "tool_call_id": "t2", "content": ""},
        {"role": "user", "content": "thanks"},
    ])
    assert system == "sys A"
    assert [m["role"] for m in msgs] == ["user", "assistant", "user"]
    assert msgs[1]["content"][1] == {"type": "tool_use", "id": "t1", "name": "exec", "input": {"command": "ls"}}
    results = msgs[2]["content"]
    assert results[0] == {"type": "tool_result", "tool_use_id": "t1", "content": "a.txt"}
    assert results[1]["content"] == "(no output)"
    assert results[2] == {"type": "text", "text": "thanks"}  # merged into the same user turn


def test_convert_messages_leading_assistant_gets_user_turn():
    _, msgs = convert_messages([{"role": "assistant", "content": "hi"}])
    assert msgs[0]["role"] == "user"


def test_convert_tools():
    tools = [{"type": "function", "function": {"name": "exec", "description": "d", "parameters": {"type": "object"}}}]
    assert convert_tools(tools) == [{"name": "exec", "description": "d", "input_schema": {"type": "object"}}]
    assert convert_tools(None) is None


def _sse(events):
    return "".join(f"event: {e['type']}\ndata: {json.dumps(e)}\n\n" for e in events)


ANTHROPIC_STREAM = [
    {"type": "message_start", "message": {"usage": {"input_tokens": 50, "cache_read_input_tokens": 10}}},
    {"type": "content_block_start", "index": 0, "content_block": {"type": "text", "text": ""}},
    {"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": "Let me "}},
    {"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": "check."}},
    {"type": "content_block_stop", "index": 0},
    {"type": "content_block_start", "index": 1, "content_block": {"type": "tool_use", "id": "tu1", "name": "exec"}},
    {"type": "content_block_delta", "index": 1, "delta": {"type": "input_json_delta", "partial_json": '{"comm'}},
    {"type": "content_block_delta", "index": 1, "delta": {"type": "input_json_delta", "partial_json": 'and": "ls"}'}},
    {"type": "content_block_stop", "index": 1},
    {"type": "message_delta", "delta": {"stop_reason": "tool_use"}, "usage": {"output_tokens": 12}},
    {"type": "message_stop"},
]


async def test_anthropic_stream_text_tool_usage_and_request_shape():
    seen = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["url"] = str(request.url)
        seen["headers"] = request.headers
        seen["body"] = json.loads(request.content)
        return httpx.Response(200, text=_sse(ANTHROPIC_STREAM), headers={"content-type": "text/event-stream"})

    p = AnthropicProvider(api_key="sk-ant", base_url="https://api.anthropic.com/v1",
                          client=httpx.AsyncClient(transport=httpx.MockTransport(handler)))
    req = ChatRequest(model="claude-sonnet-4-5", messages=[{"role": "system", "content": "S"},
                                                           {"role": "user", "content": "hi"}],
                      tools=[{"type": "function", "function": {"name": "exec", "parameters": {"type": "object"}}}])
    out = [e async for e in p.stream(req)]
    assert seen["url"] == "https://api.anthropic.com/v1/messages"
    assert seen["headers"]["x-api-key"] == "sk-ant" and seen["headers"]["anthropic-version"]
    body = seen["body"]
    assert body["system"][0]["text"] == "S" and body["system"][0]["cache_control"] == {"type": "ephemeral"}
    assert body["tools"][0]["name"] == "exec" and body["max_tokens"] > 0 and body["stream"] is True
    assert "".join(e.text for e in out if isinstance(e, TextDelta)) == "Let me check."
    tc = next(e for e in out if isinstance(e, ToolCallFinished))
    assert (tc.id, tc.name, tc.arguments) == ("tu1", "exec", {"command": "ls"})
    usage = next(e for e in out if isinstance(e, Usage))
    assert (usage.input_tokens, usage.output_tokens) == (60, 12)
    assert out[-1] == StreamEnd("tool_calls")


@pytest.mark.parametrize("status,body,exc", [
    (401, '{"error": {"type": "authentication_error"}}', AuthError),
    (400, '{"error": {"message": "prompt is too long: 250000 tokens"}}', ContextOverflowError),
    (529, '{"error": {"type": "overloaded_error"}}', RetryableError),
])
async def test_anthropic_error_mapping(status, body, exc):
    p = AnthropicProvider(api_key="k", client=httpx.AsyncClient(
        transport=httpx.MockTransport(lambda r: httpx.Response(status, text=body))))
    with pytest.raises(exc):
        _ = [e async for e in p.stream(ChatRequest(model="m", messages=[{"role": "user", "content": "x"}]))]


async def test_anthropic_list_models():
    def handler(request):
        assert request.url.path == "/v1/models"
        return httpx.Response(200, json={"data": [{"id": "claude-x", "display_name": "Claude X"}]})

    p = AnthropicProvider(api_key="k", client=httpx.AsyncClient(transport=httpx.MockTransport(handler)))
    assert await p.list_models() == [{"id": "claude-x", "description": "Claude X"}]


async def test_ollama_list_models_via_api_tags():
    def handler(request):
        assert str(request.url) == "http://localhost:11434/api/tags"
        return httpx.Response(200, json={"models": [
            {"name": "qwen2.5:7b", "details": {"parameter_size": "7.6B", "quantization_level": "Q4_K_M"}}]})

    p = OllamaProvider(client=httpx.AsyncClient(transport=httpx.MockTransport(handler)))
    assert await p.list_models() == [{"id": "qwen2.5:7b", "description": "7.6B Q4_K_M"}]
    assert p._endpoint(p.base_url) == "http://localhost:11434/v1/chat/completions"


def test_ollama_base_url_normalized():
    assert OllamaProvider(base_url="http://gpu:11434").base_url == "http://gpu:11434/v1"


def test_make_provider_anthropic_and_ollama(monkeypatch):
    monkeypatch.setenv("ANTHROPIC_API_KEY", "sk-ant")
    assert isinstance(make_provider("anthropic:claude-sonnet-4-5"), AnthropicProvider)
    monkeypatch.delenv("ANTHROPIC_API_KEY")
    with pytest.raises(ProviderConfigError):
        make_provider("anthropic:claude-sonnet-4-5")
    monkeypatch.setenv("OLLAMA_BASE_URL", "http://gpu:11434/v1")
    p = make_provider("ollama:qwen2.5")
    assert isinstance(p, OllamaProvider) and p.base_url == "http://gpu:11434/v1"
