"""Shared fixtures: never touch the real ~/.coloop from tests."""
import pytest


@pytest.fixture(autouse=True)
def _isolated_coloop_home(tmp_path_factory, monkeypatch):
    monkeypatch.setenv("COLOOP_HOME", str(tmp_path_factory.mktemp("coloop-home")))
