"""Tests for paths & config (M0 step 1)."""

import pytest

from coloop.config import ColoopConfig, load_config, save_config
from coloop.paths import coloop_home


def test_coloop_home_default(monkeypatch, tmp_path):
    monkeypatch.delenv("COLOOP_HOME", raising=False)
    monkeypatch.setenv("HOME", str(tmp_path))
    assert coloop_home() == tmp_path / ".coloop"


def test_coloop_home_env(monkeypatch, tmp_path):
    monkeypatch.setenv("COLOOP_HOME", str(tmp_path / "custom"))
    assert coloop_home() == tmp_path / "custom"


def test_default_config_values():
    cfg = ColoopConfig()
    assert cfg.model.primary == "hunyuan:hy4"
    assert cfg.model.fallback == []
    assert cfg.permissions.mode == "auto"
    assert cfg.agent.max_turns == 40


def test_config_roundtrip(tmp_path):
    path = tmp_path / "coloop.toml"
    cfg = ColoopConfig(model={"primary": "openai:gpt-4o", "fallback": ["anthropic:claude-sonnet"]})
    save_config(cfg, path)
    loaded = load_config(path)
    assert loaded.model.primary == "openai:gpt-4o"
    assert loaded.model.fallback == ["anthropic:claude-sonnet"]


def test_load_config_missing_file_returns_defaults(tmp_path):
    cfg = load_config(tmp_path / "nope.toml")
    assert cfg.model.primary == "hunyuan:hy4"


def test_load_config_invalid_toml_raises(tmp_path):
    p = tmp_path / "bad.toml"
    p.write_text("this is not = [toml")
    with pytest.raises(ValueError):
        load_config(p)
