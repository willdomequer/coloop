"""CLI smoke tests (M0 step 7) — offline via a fake provider monkeypatch."""
import json

from typer.testing import CliRunner

from coloop import cli
from coloop.llm.base import FakeProvider, TextDelta, ToolCallFinished

runner = CliRunner()


def test_version():
    res = runner.invoke(cli.app, ["version"])
    assert res.exit_code == 0
    assert "coloop" in res.output


def test_init_creates_config(tmp_path, monkeypatch):
    monkeypatch.setenv("COLOOP_HOME", str(tmp_path / "home"))
    res = runner.invoke(cli.app, ["init", "--model", "openai:gpt-4o"])
    assert res.exit_code == 0, res.output
    cfg = tmp_path / "home" / "coloop.toml"
    assert cfg.exists()
    assert "openai:gpt-4o" in cfg.read_text()
    # second run without --force keeps the file
    res2 = runner.invoke(cli.app, ["init"])
    assert res2.exit_code == 0
    assert "openai:gpt-4o" in cfg.read_text()


def test_run_json_events(tmp_path, monkeypatch):
    monkeypatch.setenv("COLOOP_HOME", str(tmp_path / "home"))
    fake = FakeProvider([[TextDelta("hi from fake")]])
    monkeypatch.setattr(cli, "_make_provider", lambda spec: fake)
    res = runner.invoke(cli.app, ["run", "hello", "--json", "--workspace", str(tmp_path)])
    assert res.exit_code == 0, res.output
    kinds = [json.loads(line)["kind"] for line in res.output.strip().splitlines() if line.startswith("{")]
    assert "run_started" in kinds and "run_finished" in kinds


def test_run_with_tool_then_answer(tmp_path, monkeypatch):
    monkeypatch.setenv("COLOOP_HOME", str(tmp_path / "home"))
    (tmp_path / "a.txt").write_text("hello")
    fake = FakeProvider([
        [ToolCallFinished(id="c1", name="read_file", arguments={"path": "a.txt"})],
        [TextDelta("file says hello")],
    ])
    monkeypatch.setattr(cli, "_make_provider", lambda spec: fake)
    res = runner.invoke(cli.app, ["run", "read a.txt", "--workspace", str(tmp_path)])
    assert res.exit_code == 0, res.output
    assert "read_file" in res.output
    assert "file says hello" in res.output


def test_run_failure_exit_code(tmp_path, monkeypatch):
    from coloop.core.errors import AuthError

    class Bad:
        async def stream(self, req):
            raise AuthError("bad key")
            yield

    monkeypatch.setenv("COLOOP_HOME", str(tmp_path / "home"))
    monkeypatch.setattr(cli, "_make_provider", lambda spec: Bad())
    res = runner.invoke(cli.app, ["run", "hello", "--workspace", str(tmp_path)])
    assert res.exit_code == 1
    assert "run_failed" in res.output
