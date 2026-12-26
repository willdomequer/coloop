"""Tests for the LLM layer: FakeProvider, openai_compat SSE parsing, router (M0 step 3)."""
import json

import httpx
import pytest

from coloop.llm.base import (
    ChatRequest,
    FakeProvider,
    ProviderError,
    StreamEnd,
    TextDelta,
    ToolCallFinished,
    Usage,
)
from coloop.llm.openai_compat import OpenAICompatProvider
from coloop.llm.router import ModelRouter
from coloop.llm.tokens import estimate_tokens


# ---------------------------------------------------------------- FakeProvider
async def test_fake_provider_scripted_text():
    p = FakeProvider([["hel", "lo", TextDelta("!")]])
    out = [e async for e in p.stream(ChatRequest(model="x", messages=[]))]
    texts = "".join(e.text for e in out if isinstance(e, TextDelta))
    assert texts == "hello!"
    assert isinstance(out[-1], StreamEnd)


async def test_fake_provider_tool_calls():
    p = FakeProvider([
        [ToolCallFinished(id="c1", name="exec", arguments={"command": "ls"})],
        [TextDelta("done")],
    ])
    first = [e async for e in p.stream(ChatRequest(model="x", messages=[]))]
    tc = [e for e in first if isinstance(e, ToolCallFinished)]
    assert len(tc) == 1 and tc[0].name == "exec" and tc[0].arguments == {"command": "ls"}
    second = [e async for e in p.stream(ChatRequest(model="x", messages=[]))]
    assert second[0].text == "done"


async def test_fake_provider_exhausted_raises():
    p = FakeProvider([["ok"]])
    _ = [e async for e in p.stream(ChatRequest(model="x", messages=[]))]
    with pytest.raises(ProviderError):
        _ = [e async for e in p.stream(ChatRequest(model="x", messages=[]))]


# ---------------------------------------------------------------- tokens
def test_estimate_tokens():
    assert estimate_tokens("") == 0
    assert estimate_tokens("abcd") >= 1
    assert estimate_tokens("a" * 300) >= 50


# ---------------------------------------------------------------- SSE parsing
def _sse(events: list[dict]) -> bytes:
    lines = []
    for ev in events:
        lines.append("data: " + json.dumps(ev))
    lines.append("data: [DONE]")
    return ("\n\n".join(lines) + "\n\n").encode()


def _chunk(delta: dict, finish: str | None = None, usage: dict | None = None):
    return {
        "id": "chatcmpl-1",
        "object": "chat.completion.chunk",
        "choices": [{"index": 0, "delta": delta, "finish_reason": finish}] if finish is not None or delta else [],
        "usage": usage,
    }


@pytest.fixture
def mock_transport():
    def handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content)
        assert body["stream"] is True
        events = [
            _chunk({"role": "assistant", "content": "Hi"}),
            _chunk({"content": " there"}),
            _chunk({}, finish="stop", usage={"prompt_tokens": 10, "completion_tokens": 3}),
        ]
        return httpx.Response(200, content=_sse(events), headers={"content-type": "text/event-stream"})

    return httpx.MockTransport(handler)


async def test_openai_compat_text_stream(mock_transport):
    client = httpx.AsyncClient(transport=mock_transport)
    p = OpenAICompatProvider(api_key="k", base_url="http://x/v1", client=client)
    events = [e async for e in p.stream(ChatRequest(model="m", messages=[{"role": "user", "content": "hi"}]))]
    assert "".join(e.text for e in events if isinstance(e, TextDelta)) == "Hi there"
    usages = [e for e in events if isinstance(e, Usage)]
    assert usages and usages[0].input_tokens == 10 and usages[0].output_tokens == 3
    assert isinstance(events[-1], StreamEnd)
    await client.aclose()


def _tool_transport():
    def handler(request):
        events = [
            _chunk({"role": "assistant", "tool_calls": [
                {"index": 0, "id": "call_1", "type": "function", "function": {"name": "exec", "arguments": ""}}]}),
            _chunk({"tool_calls": [{"index": 0, "function": {"arguments": '{"command":'}}]}),
            _chunk({"tool_calls": [{"index": 0, "function": {"arguments": '"ls -la"}'}}]}),
            _chunk({}, finish="tool_calls"),
        ]
        return httpx.Response(200, content=_sse(events), headers={"content-type": "text/event-stream"})
    return httpx.MockTransport(handler)


async def test_openai_compat_tool_call_accumulation():
    client = httpx.AsyncClient(transport=_tool_transport())
    p = OpenAICompatProvider(api_key="k", base_url="http://x/v1", client=client)
    events = [e async for e in p.stream(ChatRequest(model="m", messages=[]))]
    tcs = [e for e in events if isinstance(e, ToolCallFinished)]
    assert len(tcs) == 1
    assert tcs[0].id == "call_1" and tcs[0].name == "exec"
    assert tcs[0].arguments == {"command": "ls -la"}
    assert isinstance(events[-1], StreamEnd)
    await client.aclose()


async def test_openai_compat_http_error_maps_to_retryable():
    def handler(request):
        return httpx.Response(429, json={"error": {"message": "rate limited"}})

    client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    p = OpenAICompatProvider(api_key="k", base_url="http://x/v1", client=client)
    with pytest.raises(Exception) as ei:
        _ = [e async for e in p.stream(ChatRequest(model="m", messages=[]))]
    assert "retryable" in type(ei.value).__name__.lower() or getattr(ei.value, "status_code", None) == 429
    await client.aclose()


async def test_openai_compat_401_auth_error():
    def handler(request):
        return httpx.Response(401, json={"error": {"message": "bad key"}})

    client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    p = OpenAICompatProvider(api_key="k", base_url="http://x/v1", client=client)
    with pytest.raises(Exception) as ei:
        _ = [e async for e in p.stream(ChatRequest(model="m", messages=[]))]
    from coloop.core.errors import AuthError
    assert isinstance(ei.value, AuthError)
    await client.aclose()


async def test_openai_compat_builds_request_body():
    seen = {}

    def handler(request):
        seen["body"] = json.loads(request.content)
        seen["auth"] = request.headers.get("authorization")
        return httpx.Response(200, content=_sse([_chunk({"content": "ok"}, finish="stop")]),
                              headers={"content-type": "text/event-stream"})

    client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    p = OpenAICompatProvider(api_key="sk-x", base_url="http://x/v1", client=client)
    tools = [{"type": "function", "function": {"name": "t", "description": "d", "parameters": {"type": "object"}}}]
    _ = [e async for e in p.stream(ChatRequest(model="m", messages=[{"role": "user", "content": "hi"}],
                                               tools=tools, temperature=0.2, max_tokens=50))]
    assert seen["body"]["model"] == "m"
    assert seen["body"]["stream"] is True
    assert seen["body"]["tools"] == tools
    assert seen["body"]["temperature"] == 0.2
    assert seen["body"]["max_tokens"] == 50
    assert seen["auth"] == "Bearer sk-x"
    await client.aclose()


# ---------------------------------------------------------------- Router
def _router(primary_events, fallback_events=None, primary_fail=None):
    primary = FakeProvider(primary_events)
    if primary_fail:
        async def boom(req):
            raise primary_fail
            yield  # pragma: no cover
        primary.stream = boom  # type: ignore[assignment]
    fallbacks = []
    if fallback_events is not None:
        fallbacks.append(("openai:fallback-model", FakeProvider(fallback_events)))
    r = ModelRouter(primary=("openai:primary-model", primary), fallback=fallbacks)
    return r


async def test_router_uses_primary():
    r = _router([["hello"]])
    out = [e async for e in r.stream(ChatRequest(model="ignored", messages=[]))]
    assert "".join(e.text for e in out if isinstance(e, TextDelta)) == "hello"
    assert r.last_used == "openai:primary-model"


async def test_router_falls_back_on_retryable():
    from coloop.core.errors import RetryableError
    r = _router([["never"]], fallback_events=[["from fallback"]], primary_fail=RetryableError("429"))
    out = [e async for e in r.stream(ChatRequest(model="ignored", messages=[]))]
    assert "".join(e.text for e in out if isinstance(e, TextDelta)) == "from fallback"
    assert r.last_used == "openai:fallback-model"


async def test_router_does_not_fallback_on_auth_error():
    from coloop.core.errors import AuthError
    r = _router([["never"]], fallback_events=[["nope"]], primary_fail=AuthError("bad key"))
    with pytest.raises(AuthError):
        _ = [e async for e in r.stream(ChatRequest(model="ignored", messages=[]))]


async def test_router_retries_then_succeeds(monkeypatch):
    from coloop.core.errors import RetryableError

    class Flaky:
        def __init__(self):
            self.calls = 0

        async def stream(self, req):
            self.calls += 1
            if self.calls < 2:
                raise RetryableError("429")
            yield TextDelta("ok")
            yield StreamEnd("stop")

    f = Flaky()
    r = ModelRouter(primary=("openai:m", f), fallback=[], max_retries=2, backoff_base=0.0)
    out = [e async for e in r.stream(ChatRequest(model="ignored", messages=[]))]
    assert "".join(e.text for e in out if isinstance(e, TextDelta)) == "ok"
    assert f.calls == 2


def test_parse_model_spec():
    from coloop.llm.router import parse_model_spec
    assert parse_model_spec("openai:gpt-4o") == ("openai", "gpt-4o")
    assert parse_model_spec("gpt-4o") == (None, "gpt-4o")


# ---------------------------------------------------------------- hunyuan
def test_endpoint_accepts_full_url():
    from coloop.llm.openai_compat import OpenAICompatProvider as P
    assert P._endpoint("https://x/v1") == "https://x/v1/chat/completions"
    assert P._endpoint("https://x/openapi/v1/chat/completions") == "https://x/openapi/v1/chat/completions"


def test_hunyuan_provider_reads_env(monkeypatch):
    from coloop import cli
    monkeypatch.setenv("HY_API_KEY", "hy-key")
    monkeypatch.setenv("HK_API_BASE", "https://tokenlink.woa.com/openapi/v1/chat/completions")
    p = cli._make_provider("hunyuan:hy4")
    assert p.api_key == "hy-key"
    assert p.base_url == "https://tokenlink.woa.com/openapi/v1/chat/completions"


def test_hunyuan_missing_key_exits(monkeypatch):
    import typer

    from coloop import cli
    monkeypatch.delenv("HY_API_KEY", raising=False)
    with pytest.raises(typer.Exit):
        cli._make_provider("hunyuan:hy4")


def test_default_primary_is_hunyuan():
    from coloop.config import ColoopConfig
    assert ColoopConfig().model.primary == "hunyuan:hy4"


async def test_curl_fallback_on_ssl_error(monkeypatch):
    """A transport-level SSL error retries through the curl transport."""
    from coloop.core.errors import RetryableError
    from coloop.llm.base import TextDelta
    from coloop.llm.openai_compat import OpenAICompatProvider

    class Failing:
        async def stream(self, url, payload):
            raise RetryableError("provider connection error: [SSL] record layer failure")
            yield  # pragma: no cover

    async def fake_curl(self, url, payload):
        yield TextDelta("from curl")
        yield StreamEnd("stop")

    monkeypatch.setattr(OpenAICompatProvider, "_stream_httpx", Failing().stream)
    monkeypatch.setattr(OpenAICompatProvider, "_stream_curl", fake_curl)
    p = OpenAICompatProvider(api_key="k", base_url="https://x/v1")
    out = [e async for e in p.stream(ChatRequest(model="m", messages=[]))]
    assert "".join(e.text for e in out if isinstance(e, TextDelta)) == "from curl"
