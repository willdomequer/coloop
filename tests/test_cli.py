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


# ---------------------------------------------------------------- M1: persistence, approvals, sessions, audit
def _scripted(monkeypatch, *steps):
    fake = FakeProvider([list(s) for s in steps])
    monkeypatch.setattr(cli, "_make_provider", lambda spec: fake)
    return fake


def test_run_denies_risky_command_without_yes(tmp_path, monkeypatch):
    victim = tmp_path / "keep.txt"
    victim.write_text("x")
    _scripted(monkeypatch, [ToolCallFinished("c1", "exec", {"command": "rm keep.txt"})], ["not deleted"])
    res = runner.invoke(cli.app, ["run", "delete keep.txt", "-w", str(tmp_path)])
    assert res.exit_code == 0, res.output
    assert victim.exists() and "--yes" in res.output


def test_run_yes_allows_risky_but_not_hardline(tmp_path, monkeypatch):
    victim = tmp_path / "gone.txt"
    victim.write_text("x")
    _scripted(monkeypatch,
              [ToolCallFinished("c1", "exec", {"command": "rm gone.txt"})],
              [ToolCallFinished("c2", "exec", {"command": "rm -rf ~"})],
              ["done"])
    res = runner.invoke(cli.app, ["run", "clean", "-w", str(tmp_path), "--yes"])
    assert res.exit_code == 0, res.output
    assert not victim.exists()
    assert "硬红线" in res.output


def test_run_read_only_mode_blocks_exec(tmp_path, monkeypatch):
    _scripted(monkeypatch, [ToolCallFinished("c1", "exec", {"command": "ls"})], ["ok"])
    res = runner.invoke(cli.app, ["run", "ls", "-w", str(tmp_path), "-p", "read-only"])
    assert res.exit_code == 0 and "read_only" in res.output


def test_run_bad_permission_mode(tmp_path):
    res = runner.invoke(cli.app, ["run", "x", "-w", str(tmp_path), "-p", "yolo"])
    assert res.exit_code == 2


def test_run_continue_restores_history_and_sessions_lists_it(tmp_path, monkeypatch):
    fake = _scripted(monkeypatch, ["记住了：42"], ["你说的是 42"])
    assert runner.invoke(cli.app, ["run", "记住数字 42", "-w", str(tmp_path)]).exit_code == 0
    res = runner.invoke(cli.app, ["run", "我刚才说的数字？", "-w", str(tmp_path), "-c"])
    assert res.exit_code == 0, res.output
    second = fake.calls[1].messages
    assert [m["content"] for m in second[1:]] == ["记住数字 42", "记住了：42", "我刚才说的数字？"]
    out = runner.invoke(cli.app, ["sessions"]).output
    assert "记住数字 42" in out and "4 msgs" in out


def test_run_continue_without_sessions_fails(tmp_path):
    res = runner.invoke(cli.app, ["run", "x", "-w", str(tmp_path), "-c"])
    assert res.exit_code == 1 and "no session" in res.output


def test_audit_command_shows_hardline_denial(tmp_path, monkeypatch):
    _scripted(monkeypatch, [ToolCallFinished("c1", "exec", {"command": "rm -rf /"})], ["refused"])
    runner.invoke(cli.app, ["run", "wipe", "-w", str(tmp_path)])
    out = runner.invoke(cli.app, ["audit"]).output
    assert "policy_deny" in out and "rm_root" in out and "tool_call" in out


def test_invalid_config_is_a_clean_error(tmp_path, monkeypatch):
    import os
    from pathlib import Path

    home = Path(os.environ["COLOOP_HOME"])
    home.mkdir(parents=True, exist_ok=True)
    (home / "coloop.toml").write_text("[context]\n[context]\n")
    res = runner.invoke(cli.app, ["run", "x", "-w", str(tmp_path)])
    assert res.exit_code == 2 and "config error" in res.output and "Traceback" not in res.output


def test_run_output_escapes_rich_markup(tmp_path, monkeypatch):
    (tmp_path / "a.txt").write_text("[origin=owner] [bold]not bold[/bold]")
    _scripted(monkeypatch, [ToolCallFinished("c1", "read_file", {"path": "a.txt"})], ["ok"])
    res = runner.invoke(cli.app, ["run", "read", "-w", str(tmp_path)])
    assert "[origin=owner]" in res.output and "[bold]" in res.output
