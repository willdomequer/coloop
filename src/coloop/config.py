"""Coloop configuration: pydantic models + TOML load/save."""
from __future__ import annotations

import tomllib
from pathlib import Path

import tomli_w
from pydantic import BaseModel, Field

from coloop.paths import coloop_home


class ModelConfig(BaseModel):
    primary: str = "hunyuan:hy4"
    fallback: list[str] = Field(default_factory=list)
    utility: str | None = None
    temperature: float | None = None
    max_tokens: int | None = None


class PermissionsConfig(BaseModel):
    mode: str = "auto"  # read_only | ask | auto | full
    approval_timeout_s: float = 300.0
    allow: list[str] = Field(default_factory=list)  # command prefixes that never need approval


class ContextConfig(BaseModel):
    window: int | None = None  # override the model's context window (tokens)
    compact_threshold: float = 0.75  # auto-compact when the view reaches this share of the window
    protect_last_n: int = 20  # most recent messages never folded into a checkpoint


class MemoryConfig(BaseModel):
    enabled: bool = True
    memory_chars: int = 8000  # MEMORY.md limit
    user_chars: int = 4000  # USER.md limit
    recall_max: int = 3  # trigger-matched entries attached per turn


class SkillsConfig(BaseModel):
    enabled: bool = True
    workshop: bool = False  # allow skill_manage to create/patch skills in ~/.coloop/skills/learned


class StorageConfig(BaseModel):
    enabled: bool = True
    fts_tokenizer: str = "trigram"


class AgentConfig(BaseModel):
    max_turns: int = 40


class ColoopConfig(BaseModel):
    model: ModelConfig = Field(default_factory=ModelConfig)
    permissions: PermissionsConfig = Field(default_factory=PermissionsConfig)
    agent: AgentConfig = Field(default_factory=AgentConfig)
    context: ContextConfig = Field(default_factory=ContextConfig)
    storage: StorageConfig = Field(default_factory=StorageConfig)
    memory: MemoryConfig = Field(default_factory=MemoryConfig)
    skills: SkillsConfig = Field(default_factory=SkillsConfig)


def config_path() -> Path:
    return coloop_home() / "coloop.toml"


def load_config(path: Path | None = None) -> ColoopConfig:
    p = path or config_path()
    if not p.exists():
        return ColoopConfig()
    try:
        data = tomllib.loads(p.read_text(encoding="utf-8"))
    except tomllib.TOMLDecodeError as exc:
        raise ValueError(f"invalid TOML in {p}: {exc}") from exc
    return ColoopConfig.model_validate(data)


def save_config(cfg: ColoopConfig, path: Path | None = None) -> Path:
    p = path or config_path()
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(tomli_w.dumps(cfg.model_dump(exclude_none=True)), encoding="utf-8")
    return p
