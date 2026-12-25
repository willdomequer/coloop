"""/model command, provider registry and /models listing."""
import json
from pathlib import Path

import httpx
import pytest
from rich.console import Console

from coloop.config import ColoopConfig, load_config
from coloop.core.loop import AgentLoop
from coloop.llm.base import FakeProvider
from coloop.llm.openai_compat import OpenAICompatProvider
from coloop.llm.providers import ModelInfo, ProviderConfigError, make_provider, resolve_spec
from coloop.llm.router import ModelRouter
from coloop.tools.registry import ToolRegistry
from coloop.tui.repl import Repl


# ---------------------------------------------------------------- providers
def test_resolve_spec():
    assert resolve_spec("hy4-flash", "hunyuan:hy4") == "hunyuan:hy4-flash"
    assert resolve_spec("openai:gpt-4o", "hunyuan:hy4") == "openai:gpt-4o"
    assert resolve_spec("gpt-4o", "gpt-4o-mini") == "openai:gpt-4o"


def test_make_provider_errors_instead_of_exiting(monkeypatch):
    monkeypatch.delenv("OPENAI_API_KEY", raising=False)
    with pytest.raises(ProviderConfigError, match="OPENAI_API_KEY"):
        make_provider("openai:gpt-4o")
    with pytest.raises(ProviderConfigError, match="unknown provider"):
        make_provider("nope:x")


def test_hy4_context_window():
    from coloop.llm.tokens import model_window

    assert model_window("hy4") == model_window("hy4-flash") == 1_048_576


async def test_list_models_parses_openai_list_from_full_chat_url():
    seen = {}

    def handler(request):
        seen["url"] = str(request.url)
        return httpx.Response(200, json={"object": "list", "data": [
            {"id": "hy4", "context_length": 1048576, "description": "混元 Hy4"},
            {"id": "hy4-flash"},
        ]})

    client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    p = OpenAICompatProvider(api_key="k", base_url="https://gw/openapi/v1/chat/completions", client=client)
    items = await p.list_models()
    assert seen["url"] == "https://gw/openapi/v1/models"
    assert [i["id"] for i in items] == ["hy4", "hy4-flash"]
    await client.aclose()


async def test_list_models_auth_error():
    from coloop.core.errors import AuthError

    client = httpx.AsyncClient(transport=httpx.MockTransport(lambda r: httpx.Response(401, text="no")))
    p = OpenAICompatProvider(api_key="k", base_url="https://gw/v1", client=client)
    with pytest.raises(AuthError):
        await p.list_models()
    await client.aclose()


async def test_list_models_curl_fallback_on_ssl(monkeypatch):
    async def ssl_fail(self, *a, **k):
        raise httpx.ConnectError("[SSL] record layer failure")

    async def fake_curl(self, url, headers, timeout):
        assert url == "https://gw/v1/models"
        return 200, json.dumps({"data": [{"id": "hy4"}]})

    monkeypatch.setattr(httpx.AsyncClient, "get", ssl_fail)
    monkeypatch.setattr(OpenAICompatProvider, "_get_curl", fake_curl)
    p = OpenAICompatProvider(api_key="k", base_url="https://gw/v1")
    assert [i["id"] for i in await p.list_models()] == ["hy4"]
    await p.aclose()


# ---------------------------------------------------------------- /model in the REPL
MODELS = [ModelInfo("hy4", "混元 Hy4", 1_048_576), ModelInfo("hy4-flash", "", 1_048_576)]


def _repl(tmp_path, monkeypatch, models=MODELS, fallback=()):
    monkeypatch.setenv("COLOOP_HOME", str(tmp_path / "home"))
    cfg = ColoopConfig(model={"primary": "hunyuan:hy4", "fallback": list(fallback)})
    loop = AgentLoop(ModelRouter(primary=("hunyuan:hy4", FakeProvider([])), fallback=[]),
                     ToolRegistry(), tmp_path, config=cfg)
    built = []

    def factory(spec):
        if spec.startswith("openai:"):
            raise ProviderConfigError("missing API key: set OPENAI_API_KEY")
        built.append(spec)
        return FakeProvider([])

    async def lister(spec):
        if models is None:
            raise RuntimeError("network down")
        return models if spec.startswith("hunyuan:") else []

    r = Repl(loop, tmp_path, "hunyuan:hy4", provider_factory=factory, model_lister=lister)
    r.console = Console(record=True, width=120, color_system=None)
    r.interactive = False  # static list output in tests
    return r, built


def _out(r):
    return r.console.export_text(clear=False)


async def test_model_lists_choices_with_current_marked(tmp_path, monkeypatch):
    r, _ = _repl(tmp_path, monkeypatch, fallback=["openai:gpt-4o"])
    await r._cmd_model("")
    out = _out(r)
    assert "当前模型：hunyuan:hy4" in out
    assert "● 1. hunyuan:hy4 (1M ctx)" in out
    assert "2. hunyuan:hy4-flash" in out
    assert "3. openai:gpt-4o (fallback)" in out
    assert r._model_choices == ["hunyuan:hy4", "hunyuan:hy4-flash", "openai:gpt-4o"]


async def test_model_switch_by_name_keeps_history(tmp_path, monkeypatch):
    r, built = _repl(tmp_path, monkeypatch)
    r.history.append({"role": "user", "content": "earlier"})
    await r._cmd_model("hy4-flash")
    assert r.model == "hunyuan:hy4-flash"
    assert r.loop.router.primary[0] == "hunyuan:hy4-flash"
    assert r.loop.config.model.primary == "hunyuan:hy4-flash"
    assert built == ["hunyuan:hy4-flash"]
    assert r.history == [{"role": "user", "content": "earlier"}]
    assert "已切换到 hunyuan:hy4-flash" in _out(r)


async def test_model_switch_by_number(tmp_path, monkeypatch):
    r, _ = _repl(tmp_path, monkeypatch)
    await r._cmd_model("2")
    assert "先运行 /model" in _out(r) and r.model == "hunyuan:hy4"
    await r._cmd_model("")
    await r._cmd_model("2")
    assert r.model == "hunyuan:hy4-flash"
    await r._cmd_model("9")
    assert "编号超出范围" in _out(r)


async def test_model_unknown_name_rejected(tmp_path, monkeypatch):
    r, _ = _repl(tmp_path, monkeypatch)
    await r._cmd_model("hy5")
    assert r.model == "hunyuan:hy4"
    assert "没有模型 hy5" in _out(r) and "hy4-flash" in _out(r)


async def test_model_switch_provider_missing_key_keeps_current(tmp_path, monkeypatch):
    r, _ = _repl(tmp_path, monkeypatch)
    await r._cmd_model("openai:gpt-4o")
    assert r.model == "hunyuan:hy4"
    assert "OPENAI_API_KEY" in _out(r)


async def test_model_listing_failure_still_allows_switch(tmp_path, monkeypatch):
    r, _ = _repl(tmp_path, monkeypatch, models=None)
    await r._cmd_model("hy4-flash")
    assert "无法获取 hunyuan 的模型列表" in _out(r)
    assert r.model == "hunyuan:hy4-flash"


async def test_model_default_saves_config(tmp_path, monkeypatch):
    r, _ = _repl(tmp_path, monkeypatch)
    await r._cmd_model("hy4-flash --default")
    assert load_config(Path(tmp_path / "home" / "coloop.toml")).model.primary == "hunyuan:hy4-flash"
    assert "已保存为默认模型" in _out(r)


def test_hunyuan_known_models_include_hy4_flash():
    from coloop.llm.providers import known_models

    assert [m.id for m in known_models("hunyuan:hy4")] == ["hy4", "hy4-flash"]
    assert known_models("openai:gpt-4o") == []


async def test_model_list_uses_known_catalogue_when_offline(tmp_path, monkeypatch):
    r, _ = _repl(tmp_path, monkeypatch, models=None)
    await r._cmd_model("")
    out = _out(r)
    assert "● 1. hunyuan:hy4 (1M ctx)" in out
    assert "2. hunyuan:hy4-flash (1M ctx)" in out


async def test_after_switch_requests_use_new_model_and_prompt_names_it(tmp_path, monkeypatch):
    from coloop.core.loop import RunContext
    from coloop.llm.base import TextDelta

    r, _ = _repl(tmp_path, monkeypatch)
    flash = FakeProvider([[TextDelta("hi")]])
    r.provider_factory = lambda spec: flash
    await r._cmd_model("hy4-flash")
    rc = RunContext(run_id="", session_id="s", workspace=tmp_path)
    events = [e async for e in r.loop.run(rc, "你是哪个模型")]
    assert events[-1].kind == "run_finished"
    req = flash.calls[0]
    assert req.model == "hy4-flash"
    assert "Model: hunyuan:hy4-flash" in req.messages[0]["content"]


async def test_interactive_picker_switches_model(tmp_path, monkeypatch):
    import coloop.tui.repl as repl_mod

    r, _ = _repl(tmp_path, monkeypatch)
    r.interactive = True
    seen = {}

    class FakePicker:
        def __init__(self, title, rows, initial, **kw):
            seen.update(rows=[row.label for row in rows], initial=initial, meta=rows[0].meta)

        async def run_async(self):
            return 1

    monkeypatch.setattr(repl_mod, "build_picker_app", FakePicker)
    await r._cmd_model("")
    assert seen["rows"] == ["hunyuan:hy4", "hunyuan:hy4-flash"]
    assert seen["initial"] == 0 and seen["meta"].startswith("当前 · 1M ctx")
    assert r.model == "hunyuan:hy4-flash"
    assert "已切换到 hunyuan:hy4-flash" in _out(r)


async def test_interactive_picker_cancel_keeps_model(tmp_path, monkeypatch):
    import coloop.tui.repl as repl_mod

    r, _ = _repl(tmp_path, monkeypatch)
    r.interactive = True

    class Cancel:
        def __init__(self, *a, **k):
            pass

        async def run_async(self):
            return None

    monkeypatch.setattr(repl_mod, "build_picker_app", Cancel)
    await r._cmd_model("")
    assert r.model == "hunyuan:hy4"
    assert "已取消" in _out(r)


async def test_model_completions_mark_current_and_use_cache(tmp_path, monkeypatch):
    r, _ = _repl(tmp_path, monkeypatch)
    assert r._model_completions() == [("hy4", "当前"), ("hy4-flash", "1M ctx")]  # built-in catalogue
    await r._prefetch_models()
    assert [m.id for m in r._model_cache["hunyuan"]] == ["hy4", "hy4-flash"]
