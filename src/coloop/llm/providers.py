"""Provider registry: ``provider:model`` spec → configured Provider, plus model listing."""
from __future__ import annotations

import os
from dataclasses import dataclass
from typing import Any

from coloop.llm.anthropic import AnthropicProvider
from coloop.llm.base import Provider
from coloop.llm.ollama import OllamaProvider
from coloop.llm.openai_compat import OpenAICompatProvider
from coloop.llm.router import parse_model_spec

DEFAULT_PROVIDER = "openai"

PROVIDER_DEFAULTS: dict[str, dict[str, str | None]] = {
    "openai": {"base_url": "https://api.openai.com/v1", "api_key_env": "OPENAI_API_KEY"},
    "openrouter": {"base_url": "https://openrouter.ai/api/v1", "api_key_env": "OPENROUTER_API_KEY"},
    "deepseek": {"base_url": "https://api.deepseek.com/v1", "api_key_env": "DEEPSEEK_API_KEY"},
    "anthropic": {"base_url": "https://api.anthropic.com", "api_key_env": "ANTHROPIC_API_KEY"},
    "ollama": {"base_url": "http://localhost:11434/v1", "api_key_env": None},
    "vllm": {"base_url": "http://localhost:8000/v1", "api_key_env": None},
    "lmstudio": {"base_url": "http://localhost:1234/v1", "api_key_env": None},
    # 混元: key 在 HY_API_KEY，地址在 HK_API_BASE（可以是完整 /chat/completions URL）
    "hunyuan": {"base_url": None, "api_key_env": "HY_API_KEY"},
}

# provider -> environment variable that overrides its base URL
BASE_URL_ENV: dict[str, str] = {
    "hunyuan": "HK_API_BASE",
}


# Built-in model catalogue, used when a provider's /models endpoint is unreachable.
KNOWN_MODELS: dict[str, list[ModelInfo]] = {}


class ProviderConfigError(ValueError):
    """A provider cannot be built (unknown name, missing key or URL)."""


@dataclass(slots=True)
class ModelInfo:
    id: str
    description: str = ""
    context_length: int | None = None


KNOWN_MODELS["anthropic"] = [
    ModelInfo("claude-sonnet-4-5", "Claude Sonnet 4.5", 200_000),
    ModelInfo("claude-opus-4-1", "Claude Opus 4.1", 200_000),
    ModelInfo("claude-haiku-4-5", "Claude Haiku 4.5", 200_000),
]

KNOWN_MODELS["hunyuan"] = [
    ModelInfo("hy4", "混元 Hy4，MoE 770B/激活 49B，面向 Agent、Coding 与生产力场景", 1_048_576),
    ModelInfo("hy4-flash", "混元 Hy4-flash，轻量快速版", 1_048_576),
]


def known_models(spec: str) -> list[ModelInfo]:
    return list(KNOWN_MODELS.get(provider_name(spec), []))


def provider_name(spec: str) -> str:
    provider, _ = parse_model_spec(spec)
    return (provider or DEFAULT_PROVIDER).lower()


# provider prefix -> factory(spec), contributed by plugins (PluginAPI.register_provider)
PLUGIN_PROVIDERS: dict[str, Any] = {}


def make_provider(spec: str) -> Provider:
    """Build the provider for ``spec``; raises ProviderConfigError instead of exiting."""
    name = provider_name(spec)
    if name in PLUGIN_PROVIDERS:
        return PLUGIN_PROVIDERS[name](spec)
    cfg = PROVIDER_DEFAULTS.get(name)
    if cfg is None:
        known = ", ".join(sorted({*PROVIDER_DEFAULTS, *PLUGIN_PROVIDERS}))
        raise ProviderConfigError(f"unknown provider {name!r} (known: {known})")
    url_env = BASE_URL_ENV.get(name, f"{name.upper()}_BASE_URL")
    base_url = os.environ.get(url_env) or cfg["base_url"]
    key_env = cfg["api_key_env"]
    api_key = os.environ.get(key_env) if key_env else None
    if key_env and not api_key:
        raise ProviderConfigError(f"missing API key: set {key_env}")
    if not base_url:
        raise ProviderConfigError(f"missing base URL: set {url_env}")
    if name == "anthropic":
        return AnthropicProvider(api_key=api_key, base_url=base_url)
    if name == "ollama":
        return OllamaProvider(base_url=base_url)
    return OpenAICompatProvider(api_key=api_key, base_url=base_url)


def resolve_spec(arg: str, current: str) -> str:
    """``hy4-flash`` → same provider as ``current``; ``openai:gpt-4o`` stays as given."""
    arg = arg.strip()
    if ":" in arg:
        return arg
    return f"{provider_name(current)}:{arg}"


async def list_models(spec: str, timeout: float = 10.0) -> list[ModelInfo]:
    """Models offered by the provider of ``spec`` (via its ``/models`` endpoint)."""
    provider = make_provider(spec)
    try:
        raw = await provider.list_models(timeout=timeout)
    finally:
        await provider.aclose()
    out: list[ModelInfo] = []
    for item in raw:
        mid = item.get("id")
        if not mid:
            continue
        ctx = item.get("context_length")
        out.append(
            ModelInfo(
                id=str(mid),
                description=str(item.get("description") or item.get("display_name") or ""),
                context_length=int(ctx) if isinstance(ctx, int | float) else None,
            )
        )
    return out
